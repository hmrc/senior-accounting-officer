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

package uk.gov.hmrc.senioraccountingofficer.controllers

import org.apache.pekko.util.ByteString
import org.scalatest.concurrent.Eventually
import org.scalatest.time.{Millis, Seconds, Span}
import play.api.http.HeaderNames
import play.api.http.Status.*
import play.api.libs.ws.readableAsString
import play.api.libs.ws.{BodyWritable, InMemoryBody}
import support.*
import support.MockAuthHelper
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.senioraccountingofficer.controllers.CertificateControllerISpec.*
import uk.gov.hmrc.senioraccountingofficer.utils.TestDataGenerator.*

import java.time.LocalDate
import java.time.format.DateTimeFormatter

class CertificateControllerISpec extends ISpecBase with Eventually {
  override protected def usesSubmissionQueues: Boolean = true

  override implicit val patienceConfig: PatienceConfig = PatienceConfig(
    timeout = scaled(Span(30, Seconds)),
    interval = scaled(Span(150, Millis))
  )

  given HeaderCarrier = HeaderCarrier()

  override def additionalConfigs: Map[String, Any] = Map(
    "microservice.services.hip.host"                        -> wireMockHost,
    "microservice.services.hip.port"                        -> wireMockPort,
    "microservice.services.object-store.host"               -> wireMockHost,
    "microservice.services.object-store.port"               -> wireMockPort,
    "microservice.services.email.host"                      -> wireMockHost,
    "microservice.services.email.port"                      -> wireMockPort,
    "microservice.services.secure-data-exchange-proxy.host" -> wireMockHost,
    "microservice.services.secure-data-exchange-proxy.port" -> wireMockPort
  )

  given BodyWritable[String] = rawStringWriter("application/json")

  val postCertificateV2Url = s"$baseUrl/senior-accounting-officer/v2/certificate"
  val getCertificateV2Url  = s"$baseUrl/senior-accounting-officer/v2/certificate/testKey"

  "POST /v2/certificate endpoint" should {
    "respond with 202 status" in {
      MockAuthHelper.mockAuthOk()

      val response =
        wsClient
          .url(postCertificateV2Url)
          .withHttpHeaders(
            HeaderNames.AUTHORIZATION -> MockAuthHelper.testBearerToken,
            "correlationId"           -> correlationId
          )
          .post(requestBodyWithIdempotencyKey)
          .futureValue

      println(response.body[String])
      response.status mustBe 202
      response.body[String] mustBe s"""{"idempotencyKey":"testKey"}"""
    }
  }

  "GET /v2/certificate/:idempotencyKey endpoint" should {
    "respond with 204 status" in {
      MockAuthHelper.mockAuthOk()

      val response =
        wsClient
          .url(getCertificateV2Url)
          .withHttpHeaders(
            HeaderNames.AUTHORIZATION -> MockAuthHelper.testBearerToken,
            "correlationId"           -> correlationId
          )
          .get()
          .futureValue

      response.status mustBe NO_CONTENT
    }
  }
}

object CertificateControllerISpec {
  def rawStringWriter(contentType: String): BodyWritable[String] =
    BodyWritable(
      str => InMemoryBody(ByteString(str)),
      contentType
    )

  val unparsableResponse = "{"

  val crn                            = generateCrn
  val utr                            = generateUtr
  val firstContactName               = "Firstname Lastname"
  val firstContactEmail              = "Firstname.Lastname@example.com"
  val secondContactName              = "Firstname Lastname II"
  val secondContactEmail             = "Firstname.Lastname.II@example.com"
  val saoName                        = "saoName"
  val saoEmail                       = "sao@example.com"
  val submitterName                  = "submitterName"
  val companyName                    = "Example Subsidiary Ltd"
  val staffPid                       = "staffpid_123"
  val accountingPeriodEnd            = "2025-03-31"
  val remarks                        = "This is remarkable."
  val status                         = "Dormant"
  val companyType                    = "LTD"
  val isCorporationTaxQualified      = false
  val isVatQualified                 = true
  val isPayeQualified                = true
  val isInsurancePremiumTaxQualified = true
  val isStampDutyLandTaxQualified    = true
  val isStampDutyReserveTaxQualified = true
  val isPetroleumRevenueTaxQualified = true
  val isCustomsDutiesQualified       = true
  val isExciseDutiesQualified        = true
  val isBankLevyQualified            = true
  val qualificationStatement         = "test statement"

  val requestBody = s"""{
                       |  "saoName": "$saoName",
                       |  "saoDeclarationName": "$saoName",
                       |  "saoEmail": "$saoEmail",
                       |  "companies": [
                       |    {
                       |      "crn": "$crn",
                       |      "utr": "$utr",
                       |      "name": "$companyName",
                       |      "accPeriodEnd": "$accountingPeriodEnd",
                       |      "status": "$status",
                       |      "type": "LTD",
                       |      "isCorporationTaxQualified": $isCorporationTaxQualified,
                       |      "isVatQualified": $isVatQualified,
                       |      "isPayeQualified": $isPayeQualified,
                       |      "isInsurancePremiumTaxQualified": $isInsurancePremiumTaxQualified,
                       |      "isStampDutyLandTaxQualified": $isStampDutyLandTaxQualified,
                       |      "isStampDutyReserveTaxQualified": $isStampDutyReserveTaxQualified,
                       |      "isPetroleumRevenueTaxQualified": $isPetroleumRevenueTaxQualified,
                       |      "isCustomsDutiesQualified": $isCustomsDutiesQualified,
                       |      "isExciseDutiesQualified": $isExciseDutiesQualified,
                       |      "isBankLevyQualified": $isBankLevyQualified,
                       |      "qualificationStatement": "$qualificationStatement"
                       |    }
                       |  ],
                       |  "remarks": "$remarks",
                       |  "staffPid": "$staffPid"
                       |}
                       |""".stripMargin

  val requestBodyWithSubmitterName = s"""{
                                        |  "submitterName": "$submitterName",
                                        |  "saoDeclarationName": "$saoName",
                                        |  "saoName": "$saoName",
                                        |  "saoEmail": "$saoEmail",
                                        |  "companies": [
                                        |    {
                                        |      "crn": "$crn",
                                        |      "utr": "$utr",
                                        |      "name": "$companyName",
                                        |      "accPeriodEnd": "$accountingPeriodEnd",
                                        |      "status": "$status",
                                        |      "type": "LTD",
                                        |      "isCorporationTaxQualified": $isCorporationTaxQualified,
                                        |      "isVatQualified": $isVatQualified,
                                        |      "isPayeQualified": $isPayeQualified,
                                        |      "isInsurancePremiumTaxQualified": $isInsurancePremiumTaxQualified,
                                        |      "isStampDutyLandTaxQualified": $isStampDutyLandTaxQualified,
                                        |      "isStampDutyReserveTaxQualified": $isStampDutyReserveTaxQualified,
                                        |      "isPetroleumRevenueTaxQualified": $isPetroleumRevenueTaxQualified,
                                        |      "isCustomsDutiesQualified": $isCustomsDutiesQualified,
                                        |      "isExciseDutiesQualified": $isExciseDutiesQualified,
                                        |      "isBankLevyQualified": $isBankLevyQualified,
                                        |      "qualificationStatement": "$qualificationStatement"
                                        |    }
                                        |  ],
                                        |  "remarks": "$remarks",
                                        |  "staffPid": "$staffPid"
                                        |}
                                        |""".stripMargin

  val requestBodyWithIdempotencyKey = s"""{
                       |  "saoDeclarationName": "$saoName",
                       |  "saoName": "$saoName",
                       |  "saoEmail": "$saoEmail",
                       |  "companies": [
                       |    {
                       |      "crn": "$crn",
                       |      "utr": "$utr",
                       |      "name": "$companyName",
                       |      "accPeriodEnd": "$accountingPeriodEnd",
                       |      "status": "$status",
                       |      "type": "LTD",
                       |      "isCorporationTaxQualified": $isCorporationTaxQualified,
                       |      "isVatQualified": $isVatQualified,
                       |      "isPayeQualified": $isPayeQualified,
                       |      "isInsurancePremiumTaxQualified": $isInsurancePremiumTaxQualified,
                       |      "isStampDutyLandTaxQualified": $isStampDutyLandTaxQualified,
                       |      "isStampDutyReserveTaxQualified": $isStampDutyReserveTaxQualified,
                       |      "isPetroleumRevenueTaxQualified": $isPetroleumRevenueTaxQualified,
                       |      "isCustomsDutiesQualified": $isCustomsDutiesQualified,
                       |      "isExciseDutiesQualified": $isExciseDutiesQualified,
                       |      "isBankLevyQualified": $isBankLevyQualified,
                       |      "qualificationStatement": "$qualificationStatement"
                       |    }
                       |  ],
                       |  "remarks": "$remarks",
                       |  "staffPid": "$staffPid",
                       |  "idempotencyKey": "testKey"
                       |}
                       |""".stripMargin

  val getSubscriptionResponse = s"""{
                                   |  "etmpSafeId": "1234567890",
                                   |  "contacts": [
                                   |    {
                                   |      "name": "$firstContactName",
                                   |      "email": "$firstContactEmail",
                                   |      "language": "en",
                                   |      "status": "valid"
                                   |    },
                                   |    {
                                   |      "name": "$secondContactName",
                                   |      "email": "$secondContactEmail",
                                   |      "language": "cy",
                                   |      "status": "valid"
                                   |    }
                                   |  ],
                                   |  "nominatedCompany": {
                                   |    "crn": "$crn",
                                   |    "name": "$companyName",
                                   |    "utr": "$utr"
                                   |  },
                                   |  "created": "2025-09-14T14:50:58.361379",
                                   |  "updated": "2025-10-14T14:50:58.361379"
                                   |}""".stripMargin

  val customerId = "02839521"

  val retrieveCustomerResponseCustomerFound = s"""{
                                                 |  "customerId": "$customerId",
                                                 |  "existingCustomer": true,
                                                 |  "status": "Success"
                                                 |}""".stripMargin

  val retrieveCustomerResponseCustomerNotFound = """{
                                                   |  "errorDescription": "error",
                                                   |  "existingCustomer": false,
                                                   |  "status": "Failure"
                                                   |}""".stripMargin

  val retrieveCustomerRequest = s"""{
                                   |  "companyRegistrationNumber": "$crn",
                                   |  "uniqueTaxReference": "$utr"
                                   |}""".stripMargin

  val certificateReference = "CERT0008470194"

  val correlationId = "d80fd83a-2c50-4967-b596-675f7f11e241"

  val submitCertificateRequestWithoutCustomerId = s"""{
                                                     |  "saoName": "$saoName",
                                                     |  "saoEmail": "$saoEmail",
                                                     |  "staffPid": "$staffPid",
                                                     |  "remarks": "$remarks",
                                                     |  "companies": [
                                                     |    {
                                                     |      "crn": "$crn",
                                                     |      "utr": "$utr",
                                                     |      "name": "$companyName",
                                                     |      "accPeriodEnd": "$accountingPeriodEnd",
                                                     |      "status": "$status",
                                                     |      "type": "LTD",
                                                     |      "isCorporationTaxQualified": $isCorporationTaxQualified,
                                                     |      "isVatQualified": $isVatQualified,
                                                     |      "isPayeQualified": $isPayeQualified,
                                                     |      "isInsurancePremiumTaxQualified": $isInsurancePremiumTaxQualified,
                                                     |      "isStampDutyLandTaxQualified": $isStampDutyLandTaxQualified,
                                                     |      "isStampDutyReserveTaxQualified": $isStampDutyReserveTaxQualified,
                                                     |      "isPetroleumRevenueTaxQualified": $isPetroleumRevenueTaxQualified,
                                                     |      "isCustomsDutiesQualified": $isCustomsDutiesQualified,
                                                     |      "isExciseDutiesQualified": $isExciseDutiesQualified,
                                                     |      "isBankLevyQualified": $isBankLevyQualified,
                                                     |      "qualificationStatement": "$qualificationStatement"
                                                     |    }
                                                     |  ]
                                                     |}""".stripMargin

  val submitCertificateRequest = s"""{
                                    |  "saoName": "$saoName",
                                    |  "saoEmail": "$saoEmail",
                                    |  "staffPid": "$staffPid",
                                    |  "remarks": "$remarks",
                                    |  "customerId": "$customerId",
                                    |  "companies": [
                                    |    {
                                    |      "crn": "$crn",
                                    |      "utr": "$utr",
                                    |      "name": "$companyName",
                                    |      "accPeriodEnd": "$accountingPeriodEnd",
                                    |      "status": "$status",
                                    |      "type": "LTD",
                                    |      "isCorporationTaxQualified": $isCorporationTaxQualified,
                                    |      "isVatQualified": $isVatQualified,
                                    |      "isPayeQualified": $isPayeQualified,
                                    |      "isInsurancePremiumTaxQualified": $isInsurancePremiumTaxQualified,
                                    |      "isStampDutyLandTaxQualified": $isStampDutyLandTaxQualified,
                                    |      "isStampDutyReserveTaxQualified": $isStampDutyReserveTaxQualified,
                                    |      "isPetroleumRevenueTaxQualified": $isPetroleumRevenueTaxQualified,
                                    |      "isCustomsDutiesQualified": $isCustomsDutiesQualified,
                                    |      "isExciseDutiesQualified": $isExciseDutiesQualified,
                                    |      "isBankLevyQualified": $isBankLevyQualified,
                                    |      "qualificationStatement": "$qualificationStatement"
                                    |    }
                                    |  ]
                                    |}""".stripMargin

  val submitCertificateRequestWithSubmitterName = s"""{
                                                     |  "submitterName": "$submitterName",
                                                     |  "saoName": "$saoName",
                                                     |  "saoEmail": "$saoEmail",
                                                     |  "staffPid": "$staffPid",
                                                     |  "remarks": "$remarks",
                                                     |  "companies": [
                                                     |    {
                                                     |      "crn": "$crn",
                                                     |      "utr": "$utr",
                                                     |      "name": "$companyName",
                                                     |      "accPeriodEnd": "$accountingPeriodEnd",
                                                     |      "status": "$status",
                                                     |      "type": "LTD",
                                                     |      "isCorporationTaxQualified": $isCorporationTaxQualified,
                                                     |      "isVatQualified": $isVatQualified,
                                                     |      "isPayeQualified": $isPayeQualified,
                                                     |      "isInsurancePremiumTaxQualified": $isInsurancePremiumTaxQualified,
                                                     |      "isStampDutyLandTaxQualified": $isStampDutyLandTaxQualified,
                                                     |      "isStampDutyReserveTaxQualified": $isStampDutyReserveTaxQualified,
                                                     |      "isPetroleumRevenueTaxQualified": $isPetroleumRevenueTaxQualified,
                                                     |      "isCustomsDutiesQualified": $isCustomsDutiesQualified,
                                                     |      "isExciseDutiesQualified": $isExciseDutiesQualified,
                                                     |      "isBankLevyQualified": $isBankLevyQualified,
                                                     |      "qualificationStatement": "$qualificationStatement"
                                                     |    }
                                                     |  ]
                                                     |}""".stripMargin

  val submitCertificateResponse = s"""{
                                     |  "certificateRef": "$certificateReference"
                                     |}""".stripMargin

  object EmailRequests {
    val firstContactConfirmationForSaoToContacts = s"""{
                                                   |  "to": [
                                                   |    "$firstContactEmail"
                                                   |  ],
                                                   |  "templateId": "dsao_certificate_confirmation_for_sao_to_contacts",
                                                   |  "parameters": {
                                                   |    "contactName": "$firstContactName",
                                                   |    "saoName": "$saoName",
                                                   |    "referenceId": "$certificateReference"
                                                   |  }
                                                   |}""".stripMargin

    val secondContactConfirmationForSaoToContacts = s"""{
                                                    |  "to": [
                                                    |    "$secondContactEmail"
                                                    |  ],
                                                    |  "templateId": "dsao_certificate_confirmation_for_sao_to_contacts",
                                                    |  "parameters": {
                                                    |    "contactName": "$secondContactName",
                                                    |    "saoName": "$saoName",
                                                    |    "referenceId": "$certificateReference"
                                                    |  }
                                                    |}""".stripMargin

    val confirmationForSao = s"""{
                             |  "to": [
                             |    "$saoEmail"
                             |  ],
                             |  "templateId": "dsao_certificate_confirmation_for_sao",
                             |  "parameters": {
                             |    "saoName": "$saoName",
                             |    "referenceId": "$certificateReference"
                             |  }
                             |}""".stripMargin

    val firstContactConfirmationForSubmitter = s"""{
                                               |  "to": [
                                               |    "$firstContactEmail"
                                               |  ],
                                               |  "templateId": "dsao_certificate_confirmation_for_submitter",
                                               |  "parameters": {
                                               |    "contactName": "$firstContactName",
                                               |    "submitterName": "$submitterName",
                                               |    "saoName": "$saoName",
                                               |    "referenceId": "$certificateReference"
                                               |  }
                                               |}""".stripMargin

    val secondContactConfirmationForSubmitter = s"""{
                                                |  "to": [
                                                |    "$secondContactEmail"
                                                |  ],
                                                |  "templateId": "dsao_certificate_confirmation_for_submitter",
                                                |  "parameters": {
                                                |    "contactName": "$secondContactName",
                                                |    "submitterName": "$submitterName",
                                                |    "saoName": "$saoName",
                                                |    "referenceId": "$certificateReference"
                                                |  }
                                                |}""".stripMargin

    val confirmationForSubmitterSao = s"""{
                                      |  "to": [
                                      |    "$saoEmail"
                                      |  ],
                                      |  "templateId": "dsao_certificate_confirmation_for_submitter_sao",
                                      |  "parameters": {
                                      |    "submitterName": "$submitterName",
                                      |    "saoName": "$saoName",
                                      |    "referenceId": "$certificateReference"
                                      |  }
                                      |}""".stripMargin
  }

  val objectStoreUploadResponse = """{
                                    |  "contentLength": 0,
                                    |  "contentMD5": "abc",
                                    |  "lastModified": "2026-08-17T10:32:01Z",
                                    |  "location": "/some/path"
                                    |}""".stripMargin

  val pdfFilename = s"${certificateReference}_SAO_Certificate.pdf"

  val zipFilename =
    s"${LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE)}_${certificateReference}_SAO_Certificate_OFFICIAL_SENSITIVE.zip"

  val zipLocation = s"object-store/object/senior-accounting-officer/sdes/$certificateReference/$zipFilename"

  val controllerSuccessResponse = s"""{"certificateRef":"$certificateReference"}"""

  val sdesRequest = s"""{
                       |  "informationType" : "DSAO",
                       |  "file" : {
                       |    "recipientOrSender" : "Documentum",
                       |    "name" : "$zipFilename",
                       |    "location" : "https://hsopriv.hmrc.gov.uk/$zipLocation",
                       |    "checksum" : {
                       |      "algorithm" : "md5",
                       |      "value" : "69b7"
                       |    },
                       |    "size" : 0,
                       |    "properties" : [ ]
                       |  },
                       |  "audit" : {
                       |    "correlationID" : "$correlationId"
                       |  }
                       |}""".stripMargin
}
