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

package uk.gov.hmrc.senioraccountingofficer.repositories.submission

import org.mongodb.scala.MongoWriteException
import org.mongodb.scala.bson.conversions.Bson
import org.mongodb.scala.model.*
import play.api.Configuration
import uk.gov.hmrc.mongo.MongoComponent
import uk.gov.hmrc.mongo.play.json.Codecs
import uk.gov.hmrc.mongo.workitem.*
import uk.gov.hmrc.senioraccountingofficer.models.submission.*

import scala.concurrent.{ExecutionContext, Future}

import java.time.temporal.ChronoUnit.MILLIS
import java.time.{Clock, Duration, Instant}
import java.util.UUID
import java.util.concurrent.TimeUnit

class SubmissionWorkRepository(
    val step: SubmissionStep,
    mongo: MongoComponent,
    configuration: Configuration,
    clock: Clock
)(using ExecutionContext)
    extends WorkItemRepository[SubmissionCommand](
      collectionName = s"submission-${step.toString.toLowerCase}",
      mongoComponent = mongo,
      itemFormat = summon[play.api.libs.json.Format[SubmissionCommand]],
      workItemFields = WorkItemFields.default.copy(availableAt = "availableAt"),
      extraIndexes = Seq(
        IndexModel(Indexes.ascending("item.commandKey"), IndexOptions().unique(true)),
        IndexModel(Indexes.ascending("item.data.orchestrationId")),
        IndexModel(Indexes.ascending("item.expiresAt"), IndexOptions().expireAfter(0L, TimeUnit.SECONDS))
      )
    ) {

  private val duplicateKeyErrorCode = 11000

  override def now(): Instant                 = clock.instant().truncatedTo(MILLIS)
  override val inProgressRetryAfter: Duration = Duration.ofSeconds(configuration.get[Long]("work-items.lease-seconds"))

  def enqueue(command: SubmissionCommand): Future[SubmissionCommand] = {
    require(command.step == step)
    val key = Filters.equal("item.commandKey", command.commandKey)
    for {
      _         <- collection.deleteOne(Filters.and(key, Filters.lte("item.expiresAt", now()))).toFuture()
      persisted <- pushNew(command).map(_.item).recoverWith {
        case error: MongoWriteException if error.getError.getCode == duplicateKeyErrorCode =>
          command.pdfReplayRequestedAt match {
            case Some(requestedAt) if step == SubmissionStep.PackageDocumentum || step == SubmissionStep.NotifySdes =>
              replaySuccessor(command, key, requestedAt)
            case _ => collection.find(key).head().map(_.item)
          }
      }
    } yield persisted
  }

  def claim(): Future[Option[WorkItem[SubmissionCommand]]] =
    pullOutstanding(now(), now()).flatMap {
      case None       => Future.successful(None)
      case Some(work) => claimLease(work)
    }

  private def replaySuccessor(
      command: SubmissionCommand,
      key: Bson,
      requestedAt: Instant
  ): Future[SubmissionCommand] =
    collection
      .findOneAndUpdate(
        Filters.and(
          key,
          Filters.in("status", ProcessingStatus.Succeeded, ProcessingStatus.PermanentlyFailed),
          Filters.ne("item.replayRuns", command.replayRunId.getOrElse("legacy"))
        ),
        Updates.combine(
          Updates.set("item.data", Codecs.toBson(command.data)),
          Updates.set("item.operationFinished", false),
          Updates.set("item.pdfReplayRequestedAt", requestedAt),
          Updates.set("item.replayRunId", command.replayRunId.getOrElse("legacy")),
          Updates.addToSet("item.replayRuns", command.replayRunId.getOrElse("legacy")),
          Updates.max(
            "item.expiresAt",
            command.expiresAt.getOrElse(now().plusSeconds(configuration.get[Long]("work-items.retention-seconds")))
          ),
          Updates.unset("item.failure"),
          Updates.unset("item.lastError"),
          Updates.unset("item.leaseToken"),
          Updates.set("status", ProcessingStatus.Failed),
          Updates.set("availableAt", now()),
          Updates.set("updatedAt", now()),
          Updates.set("failureCount", 0)
        ),
        FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
      )
      .toFutureOption()
      .flatMap {
        case Some(work) => Future.successful(work.item)
        case None       =>
          collection.find(key).head().flatMap { work =>
            if work.item.replayRuns.contains(command.replayRunId.getOrElse("legacy")) then Future.successful(work.item)
            else
              Future.failed(new IllegalStateException("Replay successor is still active or belongs to another replay"))
          }
      }

  def replayPdf(orchestrationId: String, runId: String): Future[Boolean] = {
    require(step == SubmissionStep.EnsurePdf)
    replay(
      orchestrationId,
      "pdfReplayRequestedAt",
      Filters.in("status", ProcessingStatus.Succeeded, ProcessingStatus.PermanentlyFailed),
      runId
    )
  }

  def replaySdes(orchestrationId: String, runId: String): Future[Boolean] = {
    require(step == SubmissionStep.NotifySdes)
    replay(
      orchestrationId,
      "sdesReplayRequestedAt",
      Filters.and(
        Filters.in("status", ProcessingStatus.Succeeded, ProcessingStatus.PermanentlyFailed),
        Filters.or(
          Filters.exists("item.data.preparedEnglish", true),
          Filters.exists("item.data.prepared", true)
        ),
        Filters.or(
          Filters.equal("item.data.isWelsh", false),
          Filters.exists("item.data.isWelsh", false),
          Filters.and(
            Filters.equal("item.data.isWelsh", true),
            Filters.exists("item.data.preparedWelsh", true)
          )
        )
      ),
      runId
    )
  }

  private def replay(
      orchestrationId: String,
      marker: String,
      eligible: Bson,
      runId: String
  ): Future[Boolean] = {
    require(runId.trim.nonEmpty, "Replay run-id must not be empty")
    val requestedAt = now()
    collection
      .updateOne(
        Filters.and(
          Filters.equal("item.data.orchestrationId", orchestrationId),
          eligible,
          Filters.ne("item.replayRuns", runId),
          Filters.or(Filters.exists("item.expiresAt", false), Filters.gt("item.expiresAt", requestedAt))
        ),
        Updates.combine(
          Updates.set("status", ProcessingStatus.Failed),
          Updates.set("availableAt", requestedAt),
          Updates.set("updatedAt", requestedAt),
          Updates.set("item.operationFinished", false),
          Updates.set(s"item.$marker", requestedAt),
          Updates.set("item.replayRunId", runId),
          Updates.addToSet("item.replayRuns", runId),
          Updates
            .max("item.expiresAt", requestedAt.plusSeconds(configuration.get[Long]("work-items.retention-seconds"))),
          Updates.unset("item.failure"),
          Updates.unset("item.leaseToken"),
          Updates.unset("item.lastError")
        )
      )
      .toFuture()
      .map(_.getModifiedCount == 1)
  }

  private def claimLease(work: WorkItem[SubmissionCommand]): Future[Option[WorkItem[SubmissionCommand]]] =
    collection
      .findOneAndUpdate(
        Filters.and(
          Filters.equal("_id", work.id),
          Filters.equal("status", ProcessingStatus.InProgress),
          Filters.equal("updatedAt", work.updatedAt)
        ),
        Updates.set("item.leaseToken", UUID.randomUUID().toString),
        FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
      )
      .toFutureOption()

  private def ownedBy(work: WorkItem[SubmissionCommand], leaseToken: String): Bson = Filters.and(
    Filters.equal("_id", work.id),
    Filters.equal("status", ProcessingStatus.InProgress),
    Filters.equal("item.leaseToken", leaseToken)
  )

  private def updateOwned(work: WorkItem[SubmissionCommand], updates: Bson): Future[Unit] =
    work.item.leaseToken match {
      case None             => Future.failed(new IllegalStateException("Missing work item lease token"))
      case Some(leaseToken) =>
        collection.updateOne(ownedBy(work, leaseToken), updates).toFuture().flatMap { result =>
          if result.getMatchedCount == 1 then Future.unit
          else Future.failed(new IllegalStateException("Work item lease lost"))
        }
    }

  def heartbeat(work: WorkItem[SubmissionCommand]): Future[Unit] = updateOwned(work, Updates.set("updatedAt", now()))

  def save(work: WorkItem[SubmissionCommand], command: SubmissionCommand): Future[WorkItem[SubmissionCommand]] =
    updateOwned(
      work,
      Updates.combine(
        Updates.set("item.data", Codecs.toBson(command.data)),
        Updates.set("item.operationFinished", command.operationFinished),
        Updates.set("item.dispatched", command.dispatched),
        command.failure.fold(Updates.unset("item.failure"))(failure =>
          Updates.set("item.failure", Codecs.toBson(failure))
        ),
        Updates.set("updatedAt", now())
      )
    )
      .map(_ => work.copy(item = command))

  def finish(work: WorkItem[SubmissionCommand]): Future[Unit] = updateOwned(
    work,
    Updates.combine(
      Updates.set(
        "status",
        if work.item.failure.isDefined then ProcessingStatus.PermanentlyFailed else ProcessingStatus.Succeeded
      ),
      Updates.set("updatedAt", now()),
      if work.item.failure.isDefined then Updates.set("item.lastPermanentFailureAt", now())
      else Updates.set("item.operationFinished", work.item.operationFinished)
    )
  )

  def failureRetentionCandidates(): Future[Seq[WorkItem[SubmissionCommand]]] = collection
    .find(
      Filters.and(
        Filters.or(
          Filters.equal("status", ProcessingStatus.PermanentlyFailed),
          Filters.exists("item.lastPermanentFailureAt", true)
        ),
        Filters.or(Filters.exists("item.expiresAt", false), Filters.gt("item.expiresAt", now()))
      )
    )
    .toFuture()

  def recordLegacyFailure(work: WorkItem[SubmissionCommand]): Future[Unit] = collection
    .updateOne(
      Filters.and(
        Filters.equal("_id", work.id),
        Filters.equal("status", ProcessingStatus.PermanentlyFailed),
        Filters.equal("updatedAt", work.updatedAt),
        Filters.exists("item.lastPermanentFailureAt", false)
      ),
      Updates.set("item.lastPermanentFailureAt", work.updatedAt)
    )
    .toFuture()
    .map(_ => ())

  def extendRetention(id: String, at: Instant): Future[Boolean] = collection
    .updateMany(
      Filters.and(
        Filters.equal("item.data.orchestrationId", id),
        Filters.or(Filters.exists("item.expiresAt", false), Filters.gt("item.expiresAt", now()))
      ),
      Updates.max("item.expiresAt", at)
    )
    .toFuture()
    .map(_.getModifiedCount > 0)

  def retry(work: WorkItem[SubmissionCommand], delay: Long, error: String): Future[Unit] = updateOwned(
    work,
    Updates.combine(
      Updates.set("status", ProcessingStatus.Failed),
      Updates.set("availableAt", now().plusSeconds(delay)),
      Updates.set("updatedAt", now()),
      Updates.set("item.lastError", error),
      Updates.inc("failureCount", 1)
    )
  )

  def hasActive(orchestrationId: String): Future[Boolean] = collection
    .find(
      Filters.and(
        Filters.equal("item.data.orchestrationId", orchestrationId),
        Filters.nin("status", ProcessingStatus.Succeeded, ProcessingStatus.PermanentlyFailed)
      )
    )
    .headOption()
    .map(_.isDefined)

  def expire(orchestrationId: String, at: Instant): Future[Unit] = collection
    .updateMany(
      Filters.and(Filters.equal("item.data.orchestrationId", orchestrationId), Filters.exists("item.expiresAt", false)),
      Updates.set("item.expiresAt", at)
    )
    .toFuture()
    .map(_ => ())

  def retentionCandidates(): Future[Seq[WorkItem[SubmissionCommand]]] = collection
    .find(
      Filters.and(
        Filters.in("status", ProcessingStatus.Succeeded, ProcessingStatus.PermanentlyFailed),
        Filters.exists("item.expiresAt", false)
      )
    )
    .toFuture()
}
