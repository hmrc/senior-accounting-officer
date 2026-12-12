/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.senioraccountingofficer.services.submission

import com.codahale.metrics.{Gauge, MetricRegistry}
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import play.api.{Configuration, Logging}
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.mongo.workitem.WorkItem
import uk.gov.hmrc.senioraccountingofficer.models.submission.*
import uk.gov.hmrc.senioraccountingofficer.models.submission.SubmissionStep.*
import uk.gov.hmrc.senioraccountingofficer.repositories.submission.*

import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import java.time.{Clock, LocalTime, ZoneId}
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.{Inject, Singleton}

@Singleton
class SubmissionWorker @Inject() (
    queues: SubmissionQueues,
    states: SubmissionStateRepository,
    operations: SubmissionOperations,
    config: Configuration,
    actorSystem: ActorSystem,
    metrics: MetricRegistry,
    clock: Clock
)(using ExecutionContext)
    extends Logging {

  private val heartbeatDivisor = 3
  private val operationTimeout = config.get[Long]("work-items.operation-timeout-seconds").seconds
  private val leaseDuration    = config.get[Long]("work-items.lease-seconds")
  private val retryDelays      = config.get[Seq[Long]]("work-items.retry-delays-seconds")

  private val replayTime =
    config.getOptional[String]("work-items.replay.replay-time").map(LocalTime.parse)
  private val replayZone =
    ZoneId.of(config.getOptional[String]("work-items.replay.time-zone").getOrElse("Europe/London"))
  private val pdfReplayIds =
    config.getOptional[Seq[String]]("work-items.replay.pdf-replay-orchestration-ids").getOrElse(Seq.empty).distinct

  private val replayRunId = {
    val runId = config.getOptional[String]("work-items.replay.run-id").getOrElse("").trim
    require(
      runId.nonEmpty || (pdfReplayIds.isEmpty && config
        .getOptional[Seq[String]]("work-items.replay.sdes-replay-orchestration-ids")
        .forall(_.isEmpty)),
      "Replay run-id is required when replay IDs are configured"
    )
    runId
  }
  private val replayDue =
    replayTime.map(clock.instant().atZone(replayZone).toLocalDate.atTime(_).atZone(replayZone).toInstant)

  private val queueCounts = TrieMap.empty[String, AtomicInteger]
  require(operationTimeout.toSeconds < leaseDuration, "Operation timeout must be shorter than the work item lease")
  require(retryDelays.nonEmpty && retryDelays.forall(_ > 0), "Retry delays must be positive")

  def processNext(step: SubmissionStep): Future[Unit] = {
    val repository = queues(step)
    repository.claim().flatMap {
      case Some(work) => process(repository, work)
      case None       => Future.unit
    }
  }

  private def process(repository: SubmissionWorkRepository, work: WorkItem[SubmissionCommand]): Future[Unit] = {
    given HeaderCarrier   = HeaderCarrier(extraHeaders = Seq("correlationId" -> work.item.data.correlationId))
    val heartbeatInterval = (leaseDuration / heartbeatDivisor).seconds
    val heartbeat         = actorSystem.scheduler.scheduleWithFixedDelay(heartbeatInterval, heartbeatInterval) { () =>
      repository.heartbeat(work).recover { case NonFatal(_) => () }
      ()
    }
    val processing = for {
      _        <- if work.item.step == RetrieveSubscription then states.initialize(work.item.data) else Future.unit
      finished <- if work.item.operationFinished then Future.successful(work) else executeWorkItem(repository, work)
      _        <- repository.heartbeat(finished)
      _        <- publish(finished.item)
      _        <- Future.traverse(operations.successors(finished.item)) { next =>
        for {
          _ <- repository.heartbeat(finished)
          _ <- queues(next.step).enqueue(next)
        } yield ()
      }
      _ <- repository.finish(finished)
    } yield recordCompletion(finished.item)

    processing
      .recoverWith { case NonFatal(error) => retry(repository, work, error) }
      .andThen { case _ => heartbeat.cancel() }
  }

  private def publish(command: SubmissionCommand): Future[Unit] = command.step match {
    case RetrieveSubscription | RetrieveCustomer | SubmitDps | InitialPdf => states.publish(command)
    case _                                                                => Future.unit
  }

  private def recordCompletion(command: SubmissionCommand): Unit = {
    val metric = if command.failure.isDefined then "permanent-failure" else "completed"
    metrics.counter(s"submission.${command.step}.$metric").inc()
    if command.failure.exists(_.dpsOutcomeUnknown) then metrics.counter("submission.dps.outcome-unknown").inc()
    val message =
      s"[Submission][${command.step}][$metric][OrchestrationId=${command.data.orchestrationId}][CorrelationId=${command.data.correlationId}]"
    command.failure match {
      case Some(failure) =>
        logger.warn(
          s"$message[HttpStatus=${failure.upstreamHttpStatus.getOrElse("")}][DpsOutcomeUnknown=${failure.dpsOutcomeUnknown}]"
        )
      case None => logger.info(message)
    }
  }

  private def retry(
      repository: SubmissionWorkRepository,
      work: WorkItem[SubmissionCommand],
      error: Throwable
  ): Future[Unit] = {
    val command = work.item
    metrics.counter(s"submission.${command.step}.retry").inc()
    logger.warn(
      s"[Submission][${command.step}][Retry][OrchestrationId=${command.data.orchestrationId}][CorrelationId=${command.data.correlationId}]",
      error
    )
    val delay = retryDelays(math.min(work.failureCount, retryDelays.size - 1))
    repository.retry(work, delay, error.getClass.getSimpleName)
  }

  private def failedPdf(command: SubmissionCommand): SubmissionCommand =
    command.copy(operationFinished = true, data = command.data.copy(pdfAttempted = true, pdfStored = false))

  private def withTimeout[A](operation: => Future[A]): Future[A] =
    Future.firstCompletedOf(
      Seq(
        Future.unit.flatMap(_ => operation),
        after(operationTimeout, actorSystem.scheduler)(
          Future.failed(new TimeoutException("Submission operation timed out"))
        )
      )
    )

  private def executeWorkItem(repository: SubmissionWorkRepository, work: WorkItem[SubmissionCommand])(using
      HeaderCarrier
  ): Future[WorkItem[SubmissionCommand]] = {
    val command      = work.item
    val isSubmitDps  = command.step == SubmitDps
    val isInitialPdf = command.step == InitialPdf
    (command.step, command.dispatched) match {
      case (SubmitDps, true) =>
        repository.save(
          work,
          command.copy(operationFinished = true, failure = Some(SubmissionFailures.unknownDpsOutcome))
        )
      case (InitialPdf, true) => repository.save(work, failedPdf(command))
      case _                  =>
        val marked = command.step match {
          case SubmitDps | InitialPdf => repository.save(work, command.copy(dispatched = true))
          case _                      => Future.successful(work)
        }
        for {
          claimed <- marked
          result  <- withTimeout(operations.execute(claimed.item)).recoverWith {
            case NonFatal(_) if isInitialPdf  => Future.successful(failedPdf(claimed.item))
            case rejection: OperationRejected =>
              val isRetryable = rejection.retryable
              if isRetryable && isSubmitDps then
                repository.save(claimed, claimed.item.copy(dispatched = false)).flatMap(_ => Future.failed(rejection))
              else if !isRetryable then
                Future.successful(claimed.item.copy(operationFinished = true, failure = Some(rejection.failure)))
              else if isSubmitDps then
                Future.successful(
                  claimed.item.copy(operationFinished = true, failure = Some(SubmissionFailures.unknownDpsOutcome))
                )
              else Future.failed(rejection)
          }
          saved <- repository.save(claimed, result)
        } yield saved
    }
  }

  private val retentionOrder = List(
    RetrieveSubscription,
    RetrieveCustomer,
    SubmitDps,
    InitialPdf,
    SendEmail,
    EnsurePdf,
    PackageDocumentum,
    NotifySdes,
    Audit
  )

  private def isActiveOrchestration(orchestrationId: String): Future[Boolean] = {
    def loop(remaining: List[SubmissionStep]): Future[Boolean] = remaining match {
      case Nil          => Future.successful(false)
      case step :: rest =>
        queues(step).hasActive(orchestrationId).flatMap {
          case true  => Future.successful(true)
          case false => loop(rest)
        }
    }
    loop(retentionOrder)
  }

  private def replayConfigured(): Future[Unit] = for {
    _ <- Future.traverse(
      config
        .getOptional[Seq[String]]("work-items.replay.sdes-replay-orchestration-ids")
        .getOrElse(Seq.empty)
        .distinct
        .filterNot(pdfReplayIds.contains)
    ) { id =>
      queues(NotifySdes).replaySdes(id, replayRunId).map { replayed =>
        if replayed then
          logger.warn(s"[Submission][NotifySdes][ReplayRequested][OrchestrationId=$id][RunId=$replayRunId]")
      }
    }
    _ <- Future.traverse(pdfReplayIds) { id =>
      (for {
        packaging <- queues(PackageDocumentum).hasActive(id)
        notifying <- queues(NotifySdes).hasActive(id)
        replayed  <-
          if packaging || notifying then Future.successful(false) else queues(EnsurePdf).replayPdf(id, replayRunId)
      } yield replayed).map { replayed =>
        if replayed then
          logger.warn(s"[Submission][EnsurePdf][ReplayRequested][OrchestrationId=$id][RunId=$replayRunId]")
      }
    }
  } yield ()

  private def extendFailedRetention(): Future[Unit] = for {
    candidates <- Future.traverse(queues.all.values.toSeq) { repository =>
      repository.failureRetentionCandidates().flatMap { failures =>
        Future.traverse(failures) { work =>
          repository.recordLegacyFailure(work).map { _ =>
            work.item.data.orchestrationId -> work.item.lastPermanentFailureAt.getOrElse(work.updatedAt)
          }
        }
      }
    }
    _ <- Future.traverse(candidates.flatten.groupMap(_._1)(_._2).toSeq) { (id, failureTimes) =>
      val deadline = failureTimes
        .maxBy(_.toEpochMilli)
        .plusSeconds(
          config.getOptional[Long]("work-items.failed-retention-seconds").getOrElse(2592000L)
        )
      for {
        stateChanged <- states.extendRetention(id, deadline)
        workChanged  <- Future.traverse(queues.all.values.toSeq)(_.extendRetention(id, deadline))
      } yield {
        if stateChanged || workChanged.contains(true) then
          logger.info(s"[Submission][RetentionExtended][OrchestrationId=$id][ExpiresAt=$deadline]")
      }
    }
  } yield ()

  def maintain(): Future[Unit] = for {
    _ <- extendFailedRetention()

    _ <-
      if replayDue.exists(clock.instant().isBefore) then Future.unit
      else replayConfigured()
    _          <- updateQueueMetrics()
    candidates <- queues(RetrieveSubscription).retentionCandidates()
    _          <- Future.traverse(candidates) { work =>
      val orchestrationId = work.item.data.orchestrationId
      isActiveOrchestration(orchestrationId).flatMap {
        case true  => Future.unit
        case false => expireOrchestration(orchestrationId)
      }
    }
  } yield ()

  private def updateQueueMetrics(): Future[Unit] =
    Future
      .traverse(queues.all.values.toSeq) { repository =>
        repository.metrics.map(_.foreach { (name, count) =>
          val value = queueCounts.getOrElseUpdate(
            name, {
              val counter = new AtomicInteger()
              metrics.register(s"submission.queue.$name", new Gauge[Int] { def getValue: Int = counter.get() })
              counter
            }
          )
          value.set(count)
        })
      }
      .map(_ => ())

  private def expireOrchestration(orchestrationId: String): Future[Unit] = {
    val root    = queues(RetrieveSubscription)
    val expires = clock.instant().plusSeconds(config.get[Long]("work-items.retention-seconds"))
    for {
      persistedExpiry <- states.expire(orchestrationId, expires)
      _ <- Future.traverse(queues.all.values.filterNot(_ == root).toSeq)(_.expire(orchestrationId, persistedExpiry))
      _ <- root.expire(orchestrationId, persistedExpiry)
    } yield ()
  }
}
