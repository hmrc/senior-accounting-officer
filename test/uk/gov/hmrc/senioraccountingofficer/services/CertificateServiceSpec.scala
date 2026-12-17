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

package uk.gov.hmrc.senioraccountingofficer.services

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
import uk.gov.hmrc.senioraccountingofficer.connectors.{CertificateConnector, CrmmConnector, GetSubscriptionConnector}
import uk.gov.hmrc.senioraccountingofficer.models.crmm.{RetrieveCustomerRequest, RetrieveCustomerResponse}
import uk.gov.hmrc.senioraccountingofficer.models.documentum.{DocumentumPackageContext, DocumentumPackageResult}
import uk.gov.hmrc.senioraccountingofficer.models.dps.*
import uk.gov.hmrc.senioraccountingofficer.models.requests.*
import uk.gov.hmrc.senioraccountingofficer.services.CertificateServiceSpec.*
import uk.gov.hmrc.senioraccountingofficer.services.submission.SubmissionAuditSender
import uk.gov.hmrc.senioraccountingofficer.services.v1.CertificateService
import uk.gov.hmrc.senioraccountingofficer.services.v1.CertificateService.DownstreamService.*
import uk.gov.hmrc.senioraccountingofficer.services.v1.DocumentumPackageService
import uk.gov.hmrc.senioraccountingofficer.utils.TestDataGenerator.*

import scala.concurrent.{ExecutionContext, Future}

import java.time.LocalDateTime
import java.util.UUID

import CertificateService.PostCertificateResponse.*

class CertificateServiceSpec
    extends AnyFreeSpec
    with Matchers
    with MockitoSugar
    with ScalaFutures
    with BeforeAndAfterEach {

  override given patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(25, Millis))

  given ExecutionContext = ExecutionContext.global
  given HeaderCarrier    = HeaderCarrier()

  val mockCertificateDpsConnector: CertificateConnector      = mock[CertificateConnector]
  val mockGetSubscriptionConnector: GetSubscriptionConnector = mock[GetSubscriptionConnector]
  val mockCrmmConnector: CrmmConnector                       = mock[CrmmConnector]
  val mockDocumentumPackageService: DocumentumPackageService = mock[DocumentumPackageService]
  val mockPdfService: PdfService                             = mock[PdfService]
  val mockEmailService: EmailService                         = mock[EmailService]
  val mockAuditSender: SubmissionAuditSender                 = mock[SubmissionAuditSender]

  val service =
    new CertificateService(
      mockGetSubscriptionConnector,
      mockCrmmConnector,
      mockCertificateDpsConnector,
      mockDocumentumPackageService,
      mockPdfService,
      mockEmailService,
      mockAuditSender
    )

  override def beforeEach(): Unit = {
    super.beforeEach()
    reset(mockCertificateDpsConnector)
    reset(mockGetSubscriptionConnector)
    reset(mockCrmmConnector)
    reset(mockDocumentumPackageService)
    reset(mockPdfService)
    reset(mockEmailService)
    reset(mockAuditSender)
    when(mockAuditSender.certificate(any(), any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
    when(mockEmailService.sendSubmitterCertificateEmail(any(), any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
    when(mockEmailService.sendSaoCertificateEmail(any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
    when(mockEmailService.sendSaoCertificateEmail(any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
    when(mockEmailService.sendSubmitterSaoCertificateEmail(any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
    when(mockEmailService.sendSaoContactCertificateEmail(any(), any(), any(), any())(using any()))
      .thenReturn(Future.successful(()))
  }

  def configureSubscriptionResponse(
      httpStatusCode: Int = 200,
      responseBody: String = Json.stringify(Json.toJson(subscriptionResponse))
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
          CertificateDpsResponse(
            certificateRef = exampleCertificateReference
          )
        )
      )
  ): Unit = {
    when(
      mockCertificateDpsConnector.postCertificate(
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
    when(mockPdfService.generateCertificatePdf(any(), any())).thenReturn(objectStoreFileContent)
  }

  "postCertificate" - {
    "DPS get subscription endpoint response is" - {
      "200 OK" - {
        "Parseable response; Continue down happy path" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse()
          configurePdfGeneration()
          configureDocumentumPackageService()

          service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          verify(
            mockCrmmConnector,
            Times(1)
          ).retrieveCustomer(meq(RetrieveCustomerRequest(Some(nominatedCompanyCrn), Some(nominatedCompanyUtr))))(using
            any()
          )
        }

        "Unparsable response; Return malformed response error" in {
          configureSubscriptionResponse(OK, "{")

          val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          result mustBe MalformedResponse(Subscription)
        }
      }

      "400 Bad Request; Return misalignment error" in {
        configureSubscriptionResponse(BAD_REQUEST)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe Misalignment(Subscription)
      }

      "401 Unauthorized; Return downstream unauthorised error" in {
        configureSubscriptionResponse(UNAUTHORIZED)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamUnauthorised(Subscription)
      }

      "403 Forbidden; Return downstream forbidden error" in {
        configureSubscriptionResponse(FORBIDDEN)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamForbidden(Subscription)
      }

      "500 Internal Server Error; Return \"downstream service error\" error" in {
        configureSubscriptionResponse(500)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceError(Subscription)
      }

      "503 Service Unavailable; Return downstream service unavailable error" in {
        configureSubscriptionResponse(SERVICE_UNAVAILABLE)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceUnavailable(Subscription)
      }

      "an unknown response code; Return unknown failure error" in {
        configureSubscriptionResponse(618)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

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

            service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

            verify(
              mockCertificateDpsConnector,
              Times(1)
            ).postCertificate(
              meq(exampleSubscriptionId),
              meq(
                CertificateDpsRequest(
                  submitterName = Some("Firstname Lastname"),
                  saoName = expectedSaoName,
                  saoEmail = expectedSaoEmail,
                  companies = Nil,
                  customerId = Some(expectedCustomerId)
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

            service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

            verify(
              mockCertificateDpsConnector,
              Times(1)
            ).postCertificate(
              meq(exampleSubscriptionId),
              meq(
                CertificateDpsRequest(
                  submitterName = Some("Firstname Lastname"),
                  saoName = expectedSaoName,
                  saoEmail = expectedSaoEmail,
                  companies = Nil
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

          val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          result mustBe MalformedResponse(CRMM)
        }
      }

      "400 Bad Request; Return misalignment error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(BAD_REQUEST)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe Misalignment(CRMM)
      }

      "401 Unauthorized; Return downstream unauthorised error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(UNAUTHORIZED)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamUnauthorised(CRMM)
      }

      "403 Forbidden; Return downstream forbidden error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(FORBIDDEN)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamForbidden(CRMM)
      }

      "404 Not Found; Return misalignment error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(NOT_FOUND)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe Misalignment(CRMM)
      }

      "500 Internal Server Error; Return \"downstream service error\" error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(500)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceError(CRMM)
      }

      "503 Service Unavailable; Return downstream service unavailable error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(SERVICE_UNAVAILABLE)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceUnavailable(CRMM)
      }

      "an unknown response code; Return unknown failure error" in {
        configureSubscriptionResponse(OK)
        configureCrmmResponse(618)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe UnknownFailure(CRMM, 618)
      }
    }

    "DPS post certificate customer endpoint response is" - {
      "201 Created" - {
        "fail after DPS acceptance if direct audit delivery fails" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse(CREATED, validDpsResponseBody)
          when(mockAuditSender.certificate(any(), any(), any(), any(), any())(using any()))
            .thenReturn(Future.failed(new IllegalStateException("audit unavailable")))

          service
            .postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = false)
            .failed
            .futureValue
            .getMessage mustBe
            "audit unavailable"
          verify(mockCertificateDpsConnector).postCertificate(any(), any())(using any())
          verifyNoInteractions(mockEmailService, mockDocumentumPackageService)
        }

        "Valid response; Continue down happy path" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse(CREATED, validDpsResponseBody)
          configurePdfGeneration()
          configureDocumentumPackageService()

          val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = false).futureValue

          verify(mockAuditSender).certificate(
            meq(exampleSubscriptionId),
            meq(incomingRequest),
            meq(exampleCertificateReference),
            meq(Some(exampleCustomerId)),
            any()
          )(using any())
          result mustBe Success(exampleCertificateReference)

          val expectedDpsRequest = baseDpsRequest.copy(customerId = Some(exampleCustomerId))

          verify(mockCertificateDpsConnector)
            .postCertificate(meq(exampleSubscriptionId), meq(expectedDpsRequest))(using any())

          verify(mockDocumentumPackageService)
            .packageAndSubmit(
              meq(
                DocumentumPackageContext
                  .certificate(
                    exampleCertificateReference,
                    exampleSubscriptionId,
                    exampleNominatedCompany,
                    Some(exampleCustomerId)
                  )
              ),
              meq(objectStoreFileContent),
              meq(false)
            )(using any())
        }

        "Valid response with submitter; Send submitter confirmation email to the SAO and contacts" in {
          configureSubscriptionResponse(responseBody =
            Json.stringify(
              Json.toJson(
                GetSubscriptionDpsResponse(
                  etmpSafeId = exampleSafeId,
                  nominatedCompany = NominatedCompany(
                    crn = Some(nominatedCompanyCrn),
                    name = nominatedCompanyName,
                    utr = nominatedCompanyUtr
                  ),
                  contacts = exampleContacts,
                  created = created,
                  updated = updated
                )
              )
            )
          )
          configureCrmmResponse()
          configureDpsResponse(CREATED, validDpsResponseBody)
          configurePdfGeneration()
          configureDocumentumPackageService()

          service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          verify(mockEmailService, Times(1)).sendSubmitterSaoCertificateEmail(
            email = expectedSaoEmail,
            saoName = expectedSaoName,
            submitterName = "Firstname Lastname",
            referenceId = exampleCertificateReference
          )

          exampleContacts.foreach { contact =>
            verify(mockEmailService, Times(1)).sendSubmitterCertificateEmail(
              contact.email,
              contact.name,
              exampleCertificateReference,
              "Firstname Lastname",
              expectedSaoName
            )
          }
        }

        "Valid response without submitter; Send SAO confirmation email to the SAO and contacts" in {
          configureSubscriptionResponse(responseBody =
            Json.stringify(
              Json.toJson(
                GetSubscriptionDpsResponse(
                  etmpSafeId = exampleSafeId,
                  nominatedCompany = NominatedCompany(
                    crn = Some(nominatedCompanyCrn),
                    name = nominatedCompanyName,
                    utr = nominatedCompanyUtr
                  ),
                  contacts = exampleContacts,
                  created = created,
                  updated = updated
                )
              )
            )
          )
          configureCrmmResponse()
          configureDpsResponse(CREATED, validDpsResponseBody)
          configurePdfGeneration()
          configureDocumentumPackageService()

          service
            .postCertificate(exampleSubscriptionId, incomingRequest.copy(submitterName = None), isWelsh = true)
            .futureValue

          verify(mockEmailService, Times(1)).sendSaoCertificateEmail(
            expectedSaoEmail,
            expectedSaoName,
            expectedSaoName,
            exampleCertificateReference
          )

          exampleContacts.foreach { contact =>
            verify(mockEmailService, Times(1)).sendSaoContactCertificateEmail(
              contact.email,
              contact.name,
              exampleCertificateReference,
              expectedSaoName
            )
          }

        }

        "Invalid response; Return malformed response error" in {
          configureSubscriptionResponse()
          configureCrmmResponse()
          configureDpsResponse(CREATED, "{")

          val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

          verify(mockEmailService, Times(0)).sendSubmitterCertificateEmail(any(), any(), any(), any(), any())(using
            any()
          )
          verify(mockEmailService, Times(0)).sendSaoCertificateEmail(any(), any(), any(), any())(using any())
          verify(mockEmailService, Times(0)).sendSaoContactCertificateEmail(any(), any(), any(), any())(using
            any()
          )
          result mustBe MalformedResponse(DPS)
        }
      }

      "400 Bad Request; Return misalignment error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(BAD_REQUEST)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe Misalignment(DPS)
      }

      "401 Unauthorized; Return downstream unauthorised error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(UNAUTHORIZED)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamUnauthorised(DPS)
      }

      "403 Forbidden; Return downstream forbidden error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(FORBIDDEN)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamForbidden(DPS)
      }

      "500 Internal Server Error; Return \"downstream service error\" error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(INTERNAL_SERVER_ERROR)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceError(DPS)
      }

      "503 Service Unavailable; Return downstream service unavailable error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(SERVICE_UNAVAILABLE)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe DownstreamServiceUnavailable(DPS)
      }

      "an unknown response code; Return unknown failure error" in {
        configureSubscriptionResponse()
        configureCrmmResponse()
        configureDpsResponse(618)

        val result = service.postCertificate(exampleSubscriptionId, incomingRequest, isWelsh = true).futureValue

        result mustBe UnknownFailure(DPS, 618)
      }
    }
  }
}

object CertificateServiceSpec {
  val requestId                           = "123"
  val incomingRequest: CertificateRequest = CertificateRequest(
    submitterName = Some(PersonName("Firstname Lastname")),
    saoName = PersonName("Firstname Lastname"),
    saoDeclarationName = PersonName("DeclarationFirstname Lastname"),
    saoEmail = Email("firstname.lastname@example.com"),
    companies = CertificateCompanies(List.empty),
    remarks = None,
    staffPid = None
  )
  val baseDpsRequest: CertificateDpsRequest =
    CertificateDpsRequest(
      submitterName = Some("Firstname Lastname"),
      saoName = "Firstname Lastname",
      saoEmail = "firstname.lastname@example.com",
      companies = List.empty
    )

  val exampleSubscriptionId          = "123"
  val exampleCertificateReference    = "CRT0123456789"
  val nominatedCompanyUtr            = generateUtr
  val nominatedCompanyCrn            = generateCrn
  val nominatedCompanyName           = "company name"
  val exampleSafeId                  = "safe id"
  val exampleCustomerId              = "customer id"
  val exampleContacts: List[Contact] = List(
    Contact("contact 1", "contact1@example.com", "en", "active"),
    Contact("contact 2", "contact2@example.com", "en", "active"),
    Contact("contact 3", "contact3@example.com", "en", "active")
  )
  val created: LocalDateTime = LocalDateTime.now().minusDays(2)
  val updated: LocalDateTime = LocalDateTime.now()
  val expectedSaoName        = "Firstname Lastname"
  val expectedSaoEmail       = "firstname.lastname@example.com"

  val validDpsResponseBody: String = s"""{"certificateRef":"$exampleCertificateReference"}"""

  val exampleZipFilename: String = s"20260728_${exampleCertificateReference}_SAO_Certificate_OFFICIAL_SENSITIVE.ZIP"
  val examplePdfFilename: String = s"${exampleCertificateReference}_SAO_Certificate.pdf"

  val objectStoreFileContent: Source[ByteString, NotUsed] = Source.single(ByteString("dummy file content"))

  val exampleNominatedCompany: NominatedCompany =
    NominatedCompany(crn = Some(nominatedCompanyCrn), name = nominatedCompanyName, utr = nominatedCompanyUtr)

  val subscriptionResponse: GetSubscriptionDpsResponse = GetSubscriptionDpsResponse(
    etmpSafeId = exampleSafeId,
    nominatedCompany = exampleNominatedCompany,
    contacts = Nil,
    created = created,
    updated = updated
  )
}
