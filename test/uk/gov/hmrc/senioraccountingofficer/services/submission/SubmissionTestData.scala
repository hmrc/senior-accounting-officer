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

import uk.gov.hmrc.senioraccountingofficer.models.documentum.PreparedSdesSubmission
import uk.gov.hmrc.senioraccountingofficer.models.dps.{Contact, GetSubscriptionDpsResponse, NominatedCompany}
import uk.gov.hmrc.senioraccountingofficer.models.requests.*
import uk.gov.hmrc.senioraccountingofficer.models.submission.*
import uk.gov.hmrc.senioraccountingofficer.utils.TestDataGenerator.generateUtr

import java.time.{Instant, LocalDate, LocalDateTime}

object SubmissionTestData {

  val replayRequestedAt: Instant                     = Instant.parse("2026-11-18T10:00:00Z")
  val preparedSdesSubmission: PreparedSdesSubmission = PreparedSdesSubmission(
    fileName = "file.zip",
    owner = "owner",
    objectStorePath = "/sdes/file.zip",
    checksum = "checksum",
    contentLength = 100L
  )

  val utr                               = generateUtr
  val date: LocalDate                   = LocalDate.parse("2025-12-31")
  val time: LocalDateTime               = LocalDateTime.parse("2026-10-05T10:00:00")
  val notification: NotificationRequest = NotificationRequest(
    companies = NotificationCompanies(
      value = List(
        NotificationCompany(
          crn = None,
          utr = Utr(utr),
          name = CompanyName("Example Ltd"),
          accPeriodEnd = date,
          status = CompanyStatus.Active,
          `type` = CompanyType.LTD
        )
      )
    ),
    saos = Saos(List(Sao(PersonName("Jane Smith"), None, None))),
    remarks = None,
    idempotencyKey = Some("test-key")
  )

  val certificate: CertificateRequest = CertificateRequest(
    submitterName = None,
    saoName = PersonName("Jane Smith"),
    saoDeclarationName = PersonName("Jane Smith"),
    saoEmail = Email("jane@example.com"),
    staffPid = None,
    companies = CertificateCompanies(
      value = List(
        CertificateCompany(
          crn = None,
          utr = Utr(utr),
          name = CompanyName("Example Ltd"),
          accPeriodEnd = date,
          status = CompanyStatus.Active,
          `type` = CompanyType.LTD,
          isCorporationTaxQualified = false,
          isVatQualified = false,
          isPayeQualified = false,
          isInsurancePremiumTaxQualified = false,
          isStampDutyLandTaxQualified = false,
          isStampDutyReserveTaxQualified = false,
          isPetroleumRevenueTaxQualified = false,
          isCustomsDutiesQualified = false,
          isExciseDutiesQualified = false,
          isBankLevyQualified = false,
          qualificationStatement = None
        )
      )
    ),
    remarks = None,
    idempotencyKey = Some("test-key")
  )

  val subscription: GetSubscriptionDpsResponse = GetSubscriptionDpsResponse(
    etmpSafeId = "safe-id",
    nominatedCompany = NominatedCompany(
      crn = Some("12345678"),
      name = "Example Ltd",
      utr = utr
    ),
    contacts = List(
      Contact("Contact One", "one@example.com", "en", "active"),
      Contact("Contact Two", "two@example.com", "en", "active")
    ),
    created = time,
    updated = time
  )

  def data(
      kind: SubmissionKind = SubmissionKind.Notification,
      isWelsh: Boolean,
      preparedEnglish: Option[PreparedSdesSubmission] = None
  ): SubmissionData = {
    val initial = kind match {
      case SubmissionKind.Notification =>
        SubmissionData.notification(
          "subscription",
          "correlation",
          notification,
          AuditTags.missing("/senior-accounting-officer/notification"),
          isWelsh
        )
      case SubmissionKind.Certificate =>
        SubmissionData.certificate(
          "subscription",
          "correlation",
          certificate,
          AuditTags.missing("/senior-accounting-officer/certificate"),
          isWelsh
        )
    }
    initial.copy(
      subscription = Some(subscription),
      customerNumber = Some("customer-number"),
      reference = Some("REF123"),
      submittedAt = Some(time),
      isWelsh = isWelsh,
      preparedEnglish = preparedEnglish
    )
  }

  def command(
      step: SubmissionStep,
      kind: SubmissionKind = SubmissionKind.Notification,
      isWelsh: Boolean
  ): SubmissionCommand =
    SubmissionCommand.start(data(kind, isWelsh)).next(step = step)
}
