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

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.{Materializer, SystemMaterializer}
import org.apache.pekko.util.ByteString
import org.mockito.ArgumentMatchers.{any, eq as meq}
import org.mockito.Mockito.*
import org.scalatest.*
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers
import org.scalatestplus.mockito.MockitoSugar
import play.api.http.Status.*
import play.api.libs.json.Json
import uk.gov.hmrc.http.{HeaderCarrier, HttpResponse}
import uk.gov.hmrc.objectstore.client.Path.File
import uk.gov.hmrc.objectstore.client.play.PlayObjectStoreClient
import uk.gov.hmrc.objectstore.client.{Object as StoredObject, *}
import uk.gov.hmrc.senioraccountingofficer.connectors.*
import uk.gov.hmrc.senioraccountingofficer.models.crmm.RetrieveCustomerRequest
import uk.gov.hmrc.senioraccountingofficer.models.documentum.PreparedSdesSubmission
import uk.gov.hmrc.senioraccountingofficer.models.submission.*
import uk.gov.hmrc.senioraccountingofficer.models.submission.SubmissionStep.*
import uk.gov.hmrc.senioraccountingofficer.services.PdfService
import uk.gov.hmrc.senioraccountingofficer.services.documentum.DocumentumPackageService

import scala.concurrent.{ExecutionContext, Future}

import java.time.{Clock, Instant, ZoneOffset}

import SubmissionTestData.*

class SubmissionOperationsSpec
    extends AnyFreeSpec
    with Matchers
    with Inside
    with OptionValues
    with ScalaFutures
    with MockitoSugar
    with BeforeAndAfterAll
    with BeforeAndAfterEach {

  given ActorSystem = ActorSystem("submission-operations-test")

  given Materializer = SystemMaterializer(summon[ActorSystem]).materializer

  given ExecutionContext = summon[ActorSystem].dispatcher

  given HeaderCarrier = HeaderCarrier()

  override def afterAll(): Unit = {
    summon[ActorSystem].terminate().futureValue
    super.afterAll()
  }

  val mockGetSubscriptionConnector: GetSubscriptionConnector = mock[GetSubscriptionConnector]
  val mockCrmmConnector: CrmmConnector                       = mock[CrmmConnector]
  val mockNotificationConnector: NotificationConnector       = mock[NotificationConnector]
  val mockCertificateConnector: CertificateConnector         = mock[CertificateConnector]
  val mockEmailConnector: EmailConnector                     = mock[EmailConnector]
  val mockSdesConnector: SdesConnector                       = mock[SdesConnector]
  val mockPdfService: PdfService                             = mock[PdfService]
  val mockObjectStoreClient: PlayObjectStoreClient           = mock[PlayObjectStoreClient]
  val mockDocumentumPackageService: DocumentumPackageService = mock[DocumentumPackageService]
  val mockAuditSender: SubmissionAuditSender                 = mock[SubmissionAuditSender]

  val operations = new SubmissionOperations(
    mockGetSubscriptionConnector,
    mockCrmmConnector,
    mockNotificationConnector,
    mockCertificateConnector,
    mockEmailConnector,
    mockSdesConnector,
    mockPdfService,
    mockObjectStoreClient,
    mockDocumentumPackageService,
    mockAuditSender,
    Clock.fixed(Instant.parse("2026-10-05T09:00:00Z"), ZoneOffset.UTC)
  )

  val path: File = Path.Directory("/test/").file("test.pdf")
  val stored: uk.gov.hmrc.objectstore.client.Object[Source[ByteString, NotUsed]] = StoredObject(
    path,
    Source.single(ByteString("pdf")),
    ObjectMetadata("application/pdf", 3, Md5Hash("hash"), Instant.parse("2026-10-05T09:00:00Z"), Map.empty)
  )

  def existingPdf(): Unit =
    when(mockObjectStoreClient.getObject[Source[ByteString, NotUsed]](any(), any())(using any(), any()))
      .thenReturn(Future.successful(Some(stored)))

  override def beforeEach(): Unit = {
    super.beforeEach()
    reset(
      mockGetSubscriptionConnector,
      mockCrmmConnector,
      mockNotificationConnector,
      mockCertificateConnector,
      mockEmailConnector,
      mockSdesConnector,
      mockPdfService,
      mockObjectStoreClient,
      mockDocumentumPackageService,
      mockAuditSender
    )
  }

  "execute" - {
    for {
      step   <- Seq(RetrieveSubscription, RetrieveCustomer, SubmitDps)
      status <- Seq(
        REQUEST_TIMEOUT,
        UNPROCESSABLE_ENTITY,
        TOO_MANY_REQUESTS,
        INTERNAL_SERVER_ERROR,
        SERVICE_UNAVAILABLE
      )
    } do {
      s"Check the HTTP response $status for $step returns the correct outcome" in {
        val response = Future.successful(HttpResponse(status))
        step match {
          case RetrieveSubscription =>
            when(mockGetSubscriptionConnector.getSubscription(any())(using any())).thenReturn(response)
          case RetrieveCustomer =>
            when(mockCrmmConnector.retrieveCustomer(any())(using any())).thenReturn(response)
          case SubmitDps =>
            when(mockNotificationConnector.postNotification(any(), any())(using any())).thenReturn(response)
          case _ => fail(s"Unexpected step: $step")
        }

        inside(operations.execute(command(step, isWelsh = true)).failed.futureValue) {
          case rejection: OperationRejected =>
            rejection.retryable mustBe Set(REQUEST_TIMEOUT, UNPROCESSABLE_ENTITY, TOO_MANY_REQUESTS).contains(status)
            rejection.failure.dpsOutcomeUnknown mustBe (step == SubmitDps && status >= INTERNAL_SERVER_ERROR)
        }
      }
    }

    "fail the audit step when delivery fails" in {
      val auditCommand = command(Audit, isWelsh = true)
      when(mockAuditSender.send(any())(using any()))
        .thenReturn(Future.failed(new IllegalStateException("Submission audit delivery failed")))
      operations.execute(auditCommand).failed.futureValue mustBe a[IllegalStateException]
      verify(mockAuditSender).send(any())(using any())
      verifyNoInteractions(mockNotificationConnector, mockCertificateConnector)
    }

    "missing required fields" - {
      val missingFields: Seq[(String, SubmissionData => SubmissionData, Seq[SubmissionStep], Boolean)] = Seq(
        (
          "subscription",
          _.copy(subscription = None),
          Seq(RetrieveCustomer, InitialPdf, SendEmail, PackageDocumentum),
          false
        ),
        ("reference", _.copy(reference = None), Seq(InitialPdf, SendEmail, EnsurePdf, PackageDocumentum), false),
        ("submittedAt", _.copy(submittedAt = None), Seq(InitialPdf, SendEmail, PackageDocumentum), false),
        ("preparedEnglish", _.copy(preparedEnglish = None), Seq(NotifySdes), false),
        (
          "preparedWelsh",
          _.copy(preparedWelsh = None, preparedEnglish = Some(preparedSdesSubmission)),
          Seq(NotifySdes),
          true
        )
      )

      for {
        kind                                 <- SubmissionKind.values
        (field, removeField, steps, isWelsh) <- missingFields ++ Seq(
          if kind == SubmissionKind.Notification then
            (
              "notification",
              (d: SubmissionData) => d.copy(notification = None),
              Seq(SubmitDps, InitialPdf, PackageDocumentum),
              false
            )
          else
            (
              "certificate",
              (d: SubmissionData) => d.copy(certificate = None),
              Seq(SubmitDps, InitialPdf, SendEmail),
              false
            )
        )
        step <- steps
      } do {
        s"fail $kind $step without calling downstream services when $field is missing" in {
          val submission = command(step, kind, isWelsh = isWelsh).copy(
            data = removeField(data(kind, isWelsh = isWelsh)),
            email = Some(
              SubmissionEmail(
                "Recipient",
                "recipient@example.com",
                if kind == SubmissionKind.Notification then "notification" else "sao"
              )
            )
          )

          val error = operations.execute(submission).failed.futureValue
          error mustBe a[IllegalStateException]
          error.getMessage mustBe s"Missing required submission field: $field"
          verifyNoInteractions(
            mockGetSubscriptionConnector,
            mockCrmmConnector,
            mockNotificationConnector,
            mockCertificateConnector,
            mockEmailConnector,
            mockSdesConnector,
            mockPdfService,
            mockObjectStoreClient,
            mockDocumentumPackageService
          )
        }
      }

      "fail email delivery when its recipient is missing" in {
        val error = operations.execute(command(SendEmail, isWelsh = true)).failed.futureValue
        error mustBe a[IllegalStateException]
        error.getMessage mustBe "Missing required submission field: email"
        verifyNoInteractions(mockEmailConnector)
      }

    }

    "store the subscription snapshot for customer lookup" in {
      when(mockGetSubscriptionConnector.getSubscription(any())(using any()))
        .thenReturn(Future.successful(HttpResponse(OK, Json.toJson(subscription).toString)))
      val result = operations.execute(command(RetrieveSubscription, isWelsh = true)).futureValue
      result.data.subscription mustBe Some(subscription)
    }

    "retrieve the customer using the nominated UTR and store the customer number" in {
      when(mockCrmmConnector.retrieveCustomer(any())(using any()))
        .thenReturn(Future.successful(HttpResponse(OK, """{"customerId":"found"}""")))
      operations.execute(command(RetrieveCustomer, isWelsh = true)).futureValue.data.customerNumber mustBe Some("found")
      verify(mockCrmmConnector).retrieveCustomer(
        meq(
          RetrieveCustomerRequest(subscription.nominatedCompany.crn, Some(utr))
        )
      )(using any())
    }

    "leave the customer number empty when CRMM does not return one" in {
      when(mockCrmmConnector.retrieveCustomer(any())(using any()))
        .thenReturn(Future.successful(HttpResponse(OK, "{}")))
      operations.execute(command(RetrieveCustomer, isWelsh = true)).futureValue.data.customerNumber mustBe None
    }

    for kind <- SubmissionKind.values do {
      s"submit a $kind with the customer number and store its reference" in {
        val submission = command(SubmitDps, kind, isWelsh = true)
        when(mockNotificationConnector.postNotification(any(), any())(using any()))
          .thenReturn(Future.successful(HttpResponse(CREATED, """{"notificationRef":"NOT123"}""")))
        when(mockCertificateConnector.postCertificate(any(), any())(using any()))
          .thenReturn(Future.successful(HttpResponse(CREATED, """{"certificateRef":"CRT123"}""")))
        val result = operations.execute(submission).futureValue
        result.data.reference mustBe Some(if kind == SubmissionKind.Notification then "NOT123" else "CRT123")
        if kind == SubmissionKind.Notification then
          verify(mockNotificationConnector).postNotification(
            meq("subscription"),
            meq(notification.toNotificationDpsRequest(Some("customer-number")))
          )(using any())
        else
          verify(mockCertificateConnector).postCertificate(
            meq("subscription"),
            meq(certificate.toCertificateDpsRequest(Some("customer-number")))
          )(using any())
      }

    }

    "email delivery" - {
      for (status, retryable) <- Seq(SERVICE_UNAVAILABLE -> true, BAD_REQUEST -> false) do {
        s"classify an HTTP $status rejection" in {
          val email = operations.successors(command(InitialPdf, isWelsh = true)).find(_.step == SendEmail).value
          when(mockEmailConnector.postEmail(any())(using any())).thenReturn(Future.successful(HttpResponse(status)))

          inside(operations.execute(email).failed.futureValue) { case rejection: OperationRejected =>
            rejection.retryable mustBe retryable
          }
        }
      }

      "complete when the email is accepted" in {
        val email = operations.successors(command(InitialPdf, isWelsh = true)).find(_.step == SendEmail).value
        when(mockEmailConnector.postEmail(any())(using any())).thenReturn(Future.successful(HttpResponse(ACCEPTED)))

        operations.execute(email).futureValue.operationFinished mustBe true
      }
    }

    "DPS submission" - {
      for (description, response) <- Seq(
          "server error"      -> HttpResponse(INTERNAL_SERVER_ERROR),
          "malformed success" -> HttpResponse(201, "{}")
        )
      do {
        s"record an unknown DPS outcome without retrying after a $description" in {
          when(mockNotificationConnector.postNotification(any(), any())(using any()))
            .thenReturn(Future.successful(response))

          inside(operations.execute(command(SubmitDps, isWelsh = true)).failed.futureValue) {
            case rejection: OperationRejected =>
              rejection.retryable mustBe false
              rejection.failure.dpsOutcomeUnknown mustBe true
          }
        }
      }
    }

    "reuse an existing PDF without regenerating it - English" in {
      existingPdf()
      operations.execute(command(EnsurePdf, isWelsh = false)).futureValue.operationFinished mustBe true
      verifyNoInteractions(mockPdfService)
    }

    "reuse an existing PDF without regenerating it - Welsh" in {
      existingPdf()
      operations.execute(command(EnsurePdf, isWelsh = true)).futureValue.operationFinished mustBe true
      verifyNoInteractions(mockPdfService)
    }

    "generate and upload only a missing English PDF before delivery - English" in {
      when(mockObjectStoreClient.getObject[Source[ByteString, NotUsed]](any(), any())(using any(), any()))
        .thenReturn(Future.successful(None), Future.successful(Some(stored)))
      when(mockPdfService.generateNotificationPdf(any(), any())).thenReturn(Source.single(ByteString("new-pdf")))
      when(
        mockObjectStoreClient.putObject(any(), any[Source[ByteString, ?]](), any(), any(), any(), any())(using
          any(),
          any()
        )
      )
        .thenReturn(
          Future.successful(ObjectSummaryWithMd5(path, 3, Md5Hash("hash"), Instant.parse("2026-10-05T09:00:00Z")))
        )
      val result = operations.execute(command(EnsurePdf, isWelsh = false)).futureValue
      result.operationFinished mustBe true
      val successors = operations.successors(result)
      successors.map(_.step) mustBe Seq(PackageDocumentum)
      verify(mockPdfService).generateNotificationPdf(any(), any())
    }

    "generate and upload both the Welsh and English missing PDF before delivery - Welsh" in {
      when(mockObjectStoreClient.getObject[Source[ByteString, NotUsed]](any(), any())(using any(), any()))
        .thenReturn(Future.successful(None), Future.successful(Some(stored)))
      when(mockPdfService.generateNotificationPdf(any(), any())).thenReturn(Source.single(ByteString("new-pdf")))
      when(
        mockObjectStoreClient.putObject(any(), any[Source[ByteString, ?]](), any(), any(), any(), any())(using
          any(),
          any()
        )
      )
        .thenReturn(
          Future.successful(ObjectSummaryWithMd5(path, 3, Md5Hash("hash"), Instant.parse("2026-10-05T09:00:00Z")))
        )
      val result = operations.execute(command(EnsurePdf, isWelsh = true)).futureValue
      result.operationFinished mustBe true
      val successors = operations.successors(result)
      successors.map(_.step) mustBe Seq(PackageDocumentum)
      verify(mockPdfService, times(2)).generateNotificationPdf(any(), any())
    }

    "SDES notification" - {
      "English" - {
        "refresh an existing PDF once and use the rebuilt ZIP details after a PDF replay" in {
          existingPdf()
          when(mockPdfService.generateNotificationPdf(any(), any())).thenReturn(Source.single(ByteString("new-pdf")))
          when(
            mockObjectStoreClient.putObject(any(), any[Source[ByteString, ?]](), any(), any(), any(), any())(using
              any(),
              any()
            )
          )
            .thenReturn(Future.successful(ObjectSummaryWithMd5(path, 3, Md5Hash("hash"), replayRequestedAt)))
          val rebuilt = preparedSdesSubmission.copy(checksum = "new-checksum", contentLength = 200L)
          when(mockDocumentumPackageService.preparePackage(any(), any(), any(), any())(using any()))
            .thenReturn(Future.successful(rebuilt))
          when(mockSdesConnector.notifyFileReady(any(), any(), any(), any(), any())(using any()))
            .thenReturn(Future.successful(HttpResponse(ACCEPTED)))
          val submission = command(EnsurePdf, isWelsh = false).copy(
            data = data(isWelsh = false).copy(
              preparedEnglish = Some(rebuilt.copy(checksum = "stale-checksum", contentLength = 100L))
            ),
            pdfReplayRequestedAt = Some(replayRequestedAt)
          )
          val ensured = operations.execute(submission).futureValue
          verifyNoInteractions(mockSdesConnector)
          val packaged = operations.execute(operations.successors(ensured).head).futureValue
          packaged.data.preparedEnglish mustBe Some(rebuilt)
          verifyNoInteractions(mockSdesConnector)
          val notified = operations.execute(operations.successors(packaged).head).futureValue
          operations.successors(notified) mustBe empty
          verify(mockPdfService).generateNotificationPdf(any(), any())
          verify(mockObjectStoreClient).putObject(
            any(),
            any[Source[ByteString, ?]](),
            meq(RetentionPeriod.OneWeek),
            any(),
            any(),
            any()
          )(using any(), any())
          verify(mockSdesConnector).notifyFileReady(
            meq("file.zip"),
            meq("owner"),
            meq("/sdes/file.zip"),
            meq("new-checksum"),
            meq(200L)
          )(using any())
          verifyNoInteractions(mockNotificationConnector, mockCertificateConnector, mockEmailConnector, mockAuditSender)
        }

        for (status, retryable) <- Seq(
            OK                    -> false,
            CREATED               -> false,
            299                   -> false,
            BAD_REQUEST           -> false,
            UNAUTHORIZED          -> false,
            FORBIDDEN             -> false,
            TOO_MANY_REQUESTS     -> true,
            INTERNAL_SERVER_ERROR -> true,
            SERVICE_UNAVAILABLE   -> true
          )
        do {
          s"reject HTTP $status with retryable=$retryable" in {
            val prepared = PreparedSdesSubmission(
              fileName = "file.zip",
              owner = "owner",
              objectStorePath = "/sdes/file.zip",
              checksum = "md5",
              contentLength = 100
            )
            val submission = command(NotifySdes, isWelsh = false)
              .copy(data = data(isWelsh = false).copy(preparedEnglish = Some(prepared)))
            when(mockSdesConnector.notifyFileReady(any(), any(), any(), any(), any())(using any()))
              .thenReturn(Future.successful(HttpResponse(status)))

            inside(operations.execute(submission).failed.futureValue) { case rejection: OperationRejected =>
              rejection.retryable mustBe retryable
              rejection.failure.dpsOutcomeUnknown mustBe false
            }
          }
        }
      }

      "Welsh" - {
        "refresh each existing PDF once and use the rebuilt ZIP details after a PDF replay" in {
          existingPdf()
          when(mockPdfService.generateNotificationPdf(any(), any())).thenReturn(Source.single(ByteString("new-pdf")))
          when(
            mockObjectStoreClient.putObject(any(), any[Source[ByteString, ?]](), any(), any(), any(), any())(using
              any(),
              any()
            )
          )
            .thenReturn(Future.successful(ObjectSummaryWithMd5(path, 3, Md5Hash("hash"), replayRequestedAt)))
          val rebuilt = preparedSdesSubmission.copy(checksum = "new-checksum", contentLength = 200L)
          when(mockDocumentumPackageService.preparePackage(any(), any(), any(), any())(using any()))
            .thenReturn(Future.successful(rebuilt))
          when(mockSdesConnector.notifyFileReady(any(), any(), any(), any(), any())(using any()))
            .thenReturn(Future.successful(HttpResponse(ACCEPTED)))
          val submission = command(EnsurePdf, isWelsh = true).copy(
            data = data(isWelsh = true).copy(
              preparedEnglish = Some(rebuilt.copy(checksum = "stale-checksum", contentLength = 100L)),
              preparedWelsh = Some(rebuilt.copy(checksum = "stale-checksum", contentLength = 100L))
            ),
            pdfReplayRequestedAt = Some(replayRequestedAt)
          )
          val ensured = operations.execute(submission).futureValue
          verifyNoInteractions(mockSdesConnector)
          val packaged = operations.execute(operations.successors(ensured).head).futureValue
          packaged.data.preparedEnglish mustBe Some(rebuilt)
          verifyNoInteractions(mockSdesConnector)
          val notified = operations.execute(operations.successors(packaged).head).futureValue
          operations.successors(notified) mustBe empty
          verify(mockPdfService, times(2)).generateNotificationPdf(any(), any())
          verify(mockObjectStoreClient, times(2)).putObject(
            any(),
            any[Source[ByteString, ?]](),
            meq(RetentionPeriod.OneWeek),
            any(),
            any(),
            any()
          )(using any(), any())
          verify(mockSdesConnector, times(2)).notifyFileReady(
            meq("file.zip"),
            meq("owner"),
            meq("/sdes/file.zip"),
            meq("new-checksum"),
            meq(200L)
          )(using any())
          verifyNoInteractions(mockNotificationConnector, mockCertificateConnector, mockEmailConnector, mockAuditSender)
        }

        for (status, retryable) <- Seq(
            OK                    -> false,
            CREATED               -> false,
            299                   -> false,
            BAD_REQUEST           -> false,
            UNAUTHORIZED          -> false,
            FORBIDDEN             -> false,
            TOO_MANY_REQUESTS     -> true,
            INTERNAL_SERVER_ERROR -> true,
            SERVICE_UNAVAILABLE   -> true
          )
        do {
          s"reject HTTP $status with retryable=$retryable" in {
            val prepared = PreparedSdesSubmission(
              fileName = "file.zip",
              owner = "owner",
              objectStorePath = "/sdes/file.zip",
              checksum = "md5",
              contentLength = 100
            )
            val submission = command(NotifySdes, isWelsh = true)
              .copy(data = data(isWelsh = true).copy(preparedEnglish = Some(prepared), preparedWelsh = Some(prepared)))
            when(mockSdesConnector.notifyFileReady(any(), any(), any(), any(), any())(using any()))
              .thenReturn(Future.successful(HttpResponse(status)))

            inside(operations.execute(submission).failed.futureValue) { case rejection: OperationRejected =>
              rejection.retryable mustBe retryable
              rejection.failure.dpsOutcomeUnknown mustBe false
            }
          }
        }
      }
    }

    "store the prepared SDES parameters after packaging" in {
      existingPdf()
      val prepared = PreparedSdesSubmission(
        fileName = "file.zip",
        owner = "owner",
        objectStorePath = "/sdes/file.zip",
        checksum = "md5",
        contentLength = 100
      )
      when(mockDocumentumPackageService.preparePackage(any(), any(), any(), any())(using any()))
        .thenReturn(Future.successful(prepared))
      val result = operations.execute(command(PackageDocumentum, isWelsh = true)).futureValue
      result.data.preparedEnglish mustBe Some(prepared)
    }

    "notify SDES with the prepared parameters and complete on 202 or 204 - English" in {
      val prepared = PreparedSdesSubmission(
        fileName = "file.zip",
        owner = "owner",
        objectStorePath = "/sdes/file.zip",
        checksum = "md5",
        contentLength = 100
      )
      val submission =
        command(NotifySdes, isWelsh = false).copy(data = data(isWelsh = false).copy(preparedEnglish = Some(prepared)))
      for status <- Seq(ACCEPTED, NO_CONTENT) do {
        when(mockSdesConnector.notifyFileReady(any(), any(), any(), any(), any())(using any()))
          .thenReturn(Future.successful(HttpResponse(status)))
        operations.execute(submission).futureValue.operationFinished mustBe true
      }
      verify(mockSdesConnector, times(2)).notifyFileReady(
        meq("file.zip"),
        meq("owner"),
        meq("/sdes/file.zip"),
        meq("md5"),
        meq(100L)
      )(using
        any()
      )
    }

    "notify SDES with the prepared parameters and complete on 202 or 204 - Welsh" in {
      val prepared = PreparedSdesSubmission(
        fileName = "file.zip",
        owner = "owner",
        objectStorePath = "/sdes/file.zip",
        checksum = "md5",
        contentLength = 100
      )
      val submission = command(NotifySdes, isWelsh = true)
        .copy(data = data(isWelsh = true).copy(preparedEnglish = Some(prepared), preparedWelsh = Some(prepared)))
      for status <- Seq(ACCEPTED, NO_CONTENT) do {
        when(mockSdesConnector.notifyFileReady(any(), any(), any(), any(), any())(using any()))
          .thenReturn(Future.successful(HttpResponse(status)))
        operations.execute(submission).futureValue.operationFinished mustBe true
      }
      verify(mockSdesConnector, times(4)).notifyFileReady(
        meq("file.zip"),
        meq("owner"),
        meq("/sdes/file.zip"),
        meq("md5"),
        meq(100L)
      )(using
        any()
      )
    }
  }

  "successors" - {
    "return an SDES notification with the prepared parameters after packaging" in {
      val prepared = PreparedSdesSubmission(
        fileName = "file.zip",
        owner = "owner",
        objectStorePath = "/sdes/file.zip",
        checksum = "md5",
        contentLength = 100
      )
      val submission = command(PackageDocumentum, isWelsh = true)
        .copy(data = data(isWelsh = true).copy(preparedEnglish = Some(prepared)))

      val successors = operations.successors(submission)

      successors.map(_.step) mustBe Seq(NotifySdes)
      successors.map(_.data.preparedEnglish) mustBe Seq(Some(prepared))
    }

    "return customer retrieval after subscription retrieval" in {
      operations.successors(command(RetrieveSubscription, isWelsh = true)).map(_.step) mustBe Seq(RetrieveCustomer)
    }

    for kind <- SubmissionKind.values do {
      s"fail to generate $kind recipients when the subscription is missing" in {
        val submission =
          command(InitialPdf, kind, isWelsh = true).copy(data = data(kind, isWelsh = true).copy(subscription = None))
        intercept[IllegalStateException](operations.successors(submission)).getMessage mustBe
          "Missing required submission field: subscription"
      }
    }

    for kind <- SubmissionKind.values do {
      s"create separate recipient and delivery commands after the $kind initial PDF attempt" in {
        val children = operations.successors(command(InitialPdf, kind, isWelsh = true).copy(operationFinished = true))
        children.count(_.step == EnsurePdf) mustBe 1
        children.count(_.step == SendEmail) mustBe (if kind == SubmissionKind.Notification then 2 else 3)
        children.map(_.commandKey).distinct.size mustBe children.size
      }
    }
  }
}
