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

package uk.gov.hmrc.senioraccountingofficer.services.v1

import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.mockito.ArgumentMatchers.{any, eq as meq}
import org.mockito.Mockito.*
import org.mockito.internal.verification.Times
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.must.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatestplus.mockito.MockitoSugar
import play.api.http.Status.*
import play.api.libs.json.Json
import uk.gov.hmrc.http.{HeaderCarrier, HttpResponse}
import uk.gov.hmrc.senioraccountingofficer.connectors.*
import uk.gov.hmrc.senioraccountingofficer.models.crmm.{RetrieveCustomerRequest, RetrieveCustomerResponse}
import uk.gov.hmrc.senioraccountingofficer.models.documentum.{DocumentumPackageContext, DocumentumPackageResult}
import uk.gov.hmrc.senioraccountingofficer.models.dps.*
import uk.gov.hmrc.senioraccountingofficer.models.requests.*
import uk.gov.hmrc.senioraccountingofficer.services.submission.SubmissionAuditSender
import uk.gov.hmrc.senioraccountingofficer.services.v1.NotificationService.DownstreamService
import uk.gov.hmrc.senioraccountingofficer.services.v1.NotificationService.DownstreamService.*
import uk.gov.hmrc.senioraccountingofficer.services.v1.NotificationService.PostNotificationResponse.*
import uk.gov.hmrc.senioraccountingofficer.services.v1.NotificationServiceSpec.*
import uk.gov.hmrc.senioraccountingofficer.services.{EmailService, PdfService}
import uk.gov.hmrc.senioraccountingofficer.utils.TestDataGenerator.{generateCrn, generateUtr}

import scala.concurrent.{ExecutionContext, Future}

import java.time.LocalDateTime
import java.util.UUID

class NotificationServiceSpec
    extends AnyFreeSpec
    with Matchers
    with MockitoSugar
    with ScalaFutures
    with BeforeAndAfterEach {

  override given patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(25, Millis))

  given ExecutionContext = ExecutionContext.global
  given HeaderCarrier    = HeaderCarrier()

  val mockNotificationDpsConnector: NotificationConnector    = mock[NotificationConnector]
  val mockGetSubscriptionConnector: GetSubscriptionConnector = mock[GetSubscriptionConnector]
  val mockCrmmConnector: CrmmConnector                       = mock[CrmmConnector]
  val mockDocumentumPackageService: DocumentumPackageService = mock[DocumentumPackageService]
  val mockPdfService: PdfService                             = mock[PdfService]
  val mockEmailService: EmailService                         = mock[EmailService]
  val mockAuditSender: SubmissionAuditSender                 = mock[SubmissionAuditSender]

  val service = new NotificationService(
    mockNotificationDpsConnector,
    mockGetSubscriptionConnector,
    mockCrmmConnector,
    mockDocumentumPackageService,
    mockPdfService,
    mockEmailService,
    mockAuditSender
  )

  override def beforeEach(): Unit = {
    super.beforeEach()
    reset(mockNotificationDpsConnector)
    reset(mockGetSubscriptionConnector)
    reset(mockCrmmConnector)
    reset(mockEmailService)
    reset(mockDocumentumPackageService)
    reset(mockPdfService)
    reset(mockAuditSender)
    when(mockAuditSender.notification(any(), any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
    when(mockEmailService.sendNotificationEmail(any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
  }

  def configureSubscriptionResponse(
      httpStatusCode: Int = 200,
      responseBody: String = Json.stringify(
        Json.toJson(
          GetSubscriptionDpsResponse(
            etmpSafeId = exampleSafeId,
            nominatedCompany = exampleNominatedCompany,
            contacts = exampleContacts,
            created = created,
            updated = updated
          )
        )
      )
  ): Unit = {
    when(mockGetSubscriptionConnector.getSubscription(meq(exampleSubscriptionId))(using any()))
      .thenReturn(
        Future.successful(
          HttpResponse(
            httpStatusCode,
            responseBody
          )
        )
      )
  }

  def configureCrmmResponse(
      httpStatusCode: Int = 200,
      responseBody: String = Json.stringify(
        Json.toJson(
          RetrieveCustomerResponse(
            customerId = Some(exampleCustomerId)
          )
        )
      )
  ): Unit = {
    when(
      mockCrmmConnector.retrieveCustomer(
        meq(
          RetrieveCustomerRequest(
            companyRegistrationNumber = Some(nominatedCompanyCrn),
            uniqueTaxReference = Some(nominatedCompanyUtr)
          )
        )
      )(using any())
    )
      .thenReturn(Future.successful(HttpResponse(httpStatusCode, responseBody)))
  }

  def configureDpsResponse(
      httpStatusCode: Int = 201,
      responseBody: String = Json.stringify(
        Json.toJson(
          NotificationDpsResponse(
            notificationRef = exampleNotificationReference
          )
        )
      )
  ): Unit = {
    when(
      mockNotificationDpsConnector.postNotification(
        meq(exampleSubscriptionId),
        any()
      )(using any())
    )
      .thenReturn(Future.successful(HttpResponse(httpStatusCode, responseBody)))
  }

  def configureDocumentumPackageService(): Unit = {
    when(mockDocumentumPackageService.packageAndSubmit(any(), any(), any())(using any()))
      .thenReturn(Future.successful(DocumentumPackageResult(packageAvailable = true, Some(exampleZipFilename))))
  }

  def configurePdfGeneration(): Unit = {
    when(mockPdfService.generateNotificationPdf(any(), any())).thenReturn(objectStoreFileContent)
  }

  "postNotification" - {
    "DPS get subscription endpoint response is" - {
      "200 OK" - {
        "Parseable response; Continue down happy path - English" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse()
          configurePdfGeneration()
          configureDocumentumPackageService()

          service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = false).futureValue

          verify(mockEmailService, Times(1)).sendNotificationEmail(
            exampleContacts,
            exampleNominatedCompany.name,
            exampleNotificationReference
          )
          verify(
            mockCrmmConnector,
            Times(1)
          ).retrieveCustomer(meq(RetrieveCustomerRequest(Some(nominatedCompanyCrn), Some(nominatedCompanyUtr))))(using
            any()
          )
          verify(mockDocumentumPackageService, times(1))
            .packageAndSubmit(
              meq(
                DocumentumPackageContext
                  .notification(
                    exampleNotificationReference,
                    Some(exampleCustomerId),
                    exampleSubscriptionId,
                    exampleNominatedCompany,
                    incomingRequest
                  )
              ),
              meq(objectStoreFileContent),
              any()
            )(using any())
        }

        "Parseable response; Continue down happy path - Welsh" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse()
          configurePdfGeneration()
          configureDocumentumPackageService()

          service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          verify(mockEmailService, Times(1)).sendNotificationEmail(
            exampleContacts,
            exampleNominatedCompany.name,
            exampleNotificationReference
          )
          verify(
            mockCrmmConnector,
            Times(1)
          ).retrieveCustomer(meq(RetrieveCustomerRequest(Some(nominatedCompanyCrn), Some(nominatedCompanyUtr))))(using
            any()
          )
          verify(mockDocumentumPackageService, times(2))
            .packageAndSubmit(
              meq(
                DocumentumPackageContext
                  .notification(
                    exampleNotificationReference,
                    Some(exampleCustomerId),
                    exampleSubscriptionId,
                    exampleNominatedCompany,
                    incomingRequest
                  )
              ),
              meq(objectStoreFileContent),
              any()
            )(using any())
        }

        "Unparsable response; Return malformed response error" in {
          configureSubscriptionResponse(OK, "{")

          val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
          result mustBe MalformedResponse(Subscription)
        }
      }

      "400 Bad Request; Return misalignment error" in {
        configureSubscriptionResponse(BAD_REQUEST)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe Misalignment(Subscription)
      }

      "401 Unauthorized; Return downstream unauthorised error" in {
        configureSubscriptionResponse(UNAUTHORIZED)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamUnauthorised(Subscription)
      }

      "403 Forbidden; Return downstream forbidden error" in {
        configureSubscriptionResponse(FORBIDDEN)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamForbidden(Subscription)
      }

      "500 Internal Server Error; Return \"downstream service error\" error" in {
        configureSubscriptionResponse(INTERNAL_SERVER_ERROR)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceError(Subscription)
      }

      "503 Service Unavailable; Return downstream service unavailable error" in {
        configureSubscriptionResponse(SERVICE_UNAVAILABLE)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceUnavailable(Subscription)
      }

      "an unknown response code; Return unknown failure error" in {
        configureSubscriptionResponse(618)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe UnknownFailure(Subscription, 618)
      }
    }

    "CRMM retrieve customer endpoint response is" - {
      "200 OK" - {
        "Parsable response" - {
          "Success response indicating customer found; Continue down happy path with a customer id" in {
            val expectedCustomerId = UUID.randomUUID().toString
            configureSubscriptionResponse()
            configureCrmmResponse(responseBody =
              Json.stringify(
                Json.toJson(
                  RetrieveCustomerResponse(
                    customerId = Some(expectedCustomerId)
                  )
                )
              )
            )
            configureDpsResponse()
            configurePdfGeneration()
            configureDocumentumPackageService()

            service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

            verify(
              mockNotificationDpsConnector,
              Times(1)
            ).postNotification(
              meq(exampleSubscriptionId),
              meq(
                NotificationDpsRequest(
                  companies = Nil,
                  customerId = Some(expectedCustomerId),
                  saos = Nil,
                  remarks = None,
                  staffPID = None
                )
              )
            )(using
              any()
            )
          }

          "Failure response indicating customer not found; Continue down happy path with no customer id" in {
            configureSubscriptionResponse()
            configureCrmmResponse(responseBody =
              Json.stringify(
                Json.toJson(
                  RetrieveCustomerResponse(
                    customerId = None
                  )
                )
              )
            )
            configureDpsResponse()
            configurePdfGeneration()
            configureDocumentumPackageService()

            service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

            verify(
              mockNotificationDpsConnector,
              Times(1)
            ).postNotification(
              meq(exampleSubscriptionId),
              meq(
                NotificationDpsRequest(
                  companies = Nil,
                  customerId = None,
                  saos = Nil,
                  remarks = None,
                  staffPID = None
                )
              )
            )(using
              any()
            )
          }
        }

        "Unparsable response; Return malformed response error" in {
          configureSubscriptionResponse(OK)
          configureCrmmResponse(
            OK,
            "{"
          )

          val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          result mustBe MalformedResponse(CRMM)
        }
      }

      "400 Bad Request; Return misalignment error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(BAD_REQUEST)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe Misalignment(CRMM)
      }

      "401 Unauthorized; Return downstream unauthorised error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(UNAUTHORIZED)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamUnauthorised(CRMM)
      }

      "403 Forbidden; Return downstream forbidden error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(FORBIDDEN)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamForbidden(CRMM)
      }

      "500 Internal Server Error; Return \"downstream service error\" error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(INTERNAL_SERVER_ERROR)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceError(CRMM)
      }

      "503 Service Unavailable; Return downstream service unavailable error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(SERVICE_UNAVAILABLE)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceUnavailable(CRMM)
      }

      "an unknown response code; Return unknown failure error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(618)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe UnknownFailure(CRMM, 618)
      }
    }

    "DPS post notification customer endpoint response is" - {
      "201 Created" - {
        "fail after DPS acceptance if direct audit delivery fails" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse(CREATED, validDpsResponseBody)
          when(mockAuditSender.notification(any(), any(), any(), any(), any())(using any()))
            .thenReturn(Future.failed(new IllegalStateException("audit unavailable")))

          service
            .postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true)
            .failed
            .futureValue
            .getMessage mustBe
            "audit unavailable"
          verify(mockNotificationDpsConnector).postNotification(any(), any())(using any())
          verifyNoInteractions(mockEmailService, mockDocumentumPackageService)
        }

        "Valid repsonse; Continue down happy path" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse(CREATED, validDpsResponseBody)
          configurePdfGeneration()
          configureDocumentumPackageService()

          val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          verify(mockAuditSender).notification(
            meq(exampleSubscriptionId),
            meq(incomingRequest),
            meq(exampleNotificationReference),
            meq(Some(exampleCustomerId)),
            any()
          )(using any())
          verify(mockEmailService, Times(1)).sendNotificationEmail(
            exampleContacts,
            exampleNominatedCompany.name,
            exampleNotificationReference
          )
          result mustBe Success(exampleNotificationReference)

          verify(mockDocumentumPackageService)
            .packageAndSubmit(
              meq(
                DocumentumPackageContext
                  .notification(
                    exampleNotificationReference,
                    Some(exampleCustomerId),
                    exampleSubscriptionId,
                    exampleNominatedCompany,
                    incomingRequest
                  )
              ),
              meq(objectStoreFileContent),
              meq(true)
            )(using any())
        }

        "Invalid response; Return malformed response error" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse(CREATED, "{")

          val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue
          verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
          result mustBe MalformedResponse(DPS)
        }
      }

      "400 Bad Request; Return misalignment error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(BAD_REQUEST)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue
        verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)

        result mustBe Misalignment(DPS)
      }

      "401 Unauthorized; Return downstream unauthorised error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(UNAUTHORIZED)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
        result mustBe DownstreamUnauthorised(DPS)
      }

      "403 Forbidden; Return downstream forbidden error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(FORBIDDEN)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
        result mustBe DownstreamForbidden(DPS)
      }

      "500 Internal Server Error; Return \"downstream service error\" error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(INTERNAL_SERVER_ERROR)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
        result mustBe DownstreamServiceError(DPS)
      }

      "503 Service Unavailable; Return downstream service unavailable error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(SERVICE_UNAVAILABLE)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
        result mustBe DownstreamServiceUnavailable(DPS)
      }

      "an unknown response code; Return unknown failure error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(618)

        val result = service.postNotification(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        verify(mockEmailService, Times(0)).sendNotificationEmail(any(), any(), any())(using any)
        result mustBe UnknownFailure(DPS, 618)
      }
    }
  }
}

object NotificationServiceSpec {
  val incomingRequest: NotificationRequest =
    NotificationRequest(
      NotificationCompanies(List.empty),
      Saos(List.empty),
      None
    )

  val exampleSubscriptionId        = "123"
  val exampleNotificationReference = "NOT0123456789"
  val nominatedCompanyUtr          = generateUtr
  val nominatedCompanyCrn          = generateCrn
  val nominatedCompanyName         = "company name"
  val exampleSafeId                = "safe id"
  val exampleCustomerId            = "customer id"
  val created: LocalDateTime       = LocalDateTime.now()
  val updated: LocalDateTime       = LocalDateTime.now().minusDays(1)

  val validDpsResponseBody: String = s"""{"notificationRef":"$exampleNotificationReference"}"""
  val objectStorePath: String      = s"/senior-accounting-officer/${exampleNotificationReference}/"
  val objectStoreOwner             = "senior-accounting-officer"
  val objectStoreFileContent: Source[ByteString, NotUsed] = Source.single(ByteString("dummy file content"))

  val examplePdfFilename: String = s"${exampleNotificationReference}_SAO_Notification.pdf"
  val exampleZipFilename: String = s"20260728_${exampleNotificationReference}_SAO_Notification_OFFICIAL_SENSITIVE.ZIP"

  val exampleContacts: List[Contact] =
    List(Contact("name", "email@ex.com", "en", "ACTIVE"), Contact("name2", "email2@ex.com", "en", "ACTIVE"))
  val exampleNominatedCompany: NominatedCompany =
    NominatedCompany(crn = Some(nominatedCompanyCrn), name = nominatedCompanyName, utr = nominatedCompanyUtr)

}
