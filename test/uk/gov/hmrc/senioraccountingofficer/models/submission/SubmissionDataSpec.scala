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

package uk.gov.hmrc.senioraccountingofficer.models.submission

import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpec
import play.api.libs.json.*
import uk.gov.hmrc.senioraccountingofficer.models.documentum.PreparedSdesSubmission
import uk.gov.hmrc.senioraccountingofficer.services.submission.SubmissionTestData.*

class SubmissionDataSpec extends AnyWordSpec with Matchers {
  "payload" must {
    "serialize notification data without its idempotency key" in {
      data(isWelsh = true).copy(notification = Some(notification)).payload mustBe Json.toJson(
        notification.copy(idempotencyKey = None)
      )
    }

    "serialize certificate data without its idempotency key" in {
      data(SubmissionKind.Certificate, isWelsh = true).copy(certificate = Some(certificate)).payload mustBe
        Json.toJson(certificate.copy(idempotencyKey = None))
    }

    "identify a missing notification payload even when a certificate is present" in {
      val submission = data(isWelsh = true).copy(notification = None, certificate = Some(certificate))

      val exception = intercept[IllegalStateException](submission.payload)

      exception.getMessage mustBe "Missing required submission field: notification"
    }

    "identify a missing certificate payload even when a notification is present" in {
      val submission =
        data(SubmissionKind.Certificate, isWelsh = true).copy(certificate = None, notification = Some(notification))

      val exception = intercept[IllegalStateException](submission.payload)

      exception.getMessage mustBe "Missing required submission field: certificate"
    }
  }

  "JSON normalisation" must {
    "default isWelsh to false when missing" in {
      val json = Json.toJson(data(isWelsh = true)).as[JsObject] - "isWelsh"

      val result = json.as[SubmissionData]

      result.isWelsh mustBe false
    }

    "preserve isWelsh when explicitly supplied" in {
      val json = Json.toJson(data(isWelsh = true))

      val result = json.as[SubmissionData]

      result.isWelsh mustBe true
    }

    "copy legacy prepared into preparedEnglish when missing" in {
      val preparedSdesSubmission = PreparedSdesSubmission(
        fileName = "file.zip",
        owner = "owner",
        objectStorePath = "/sdes/file.zip",
        checksum = "md5",
        contentLength = 100
      )

      val submission = data(isWelsh = false, preparedEnglish = Some(preparedSdesSubmission))

      val prepared = Json.toJson(submission).as[JsObject] \ "preparedEnglish"

      val json = (Json.toJson(submission).as[JsObject] - "preparedEnglish") + ("prepared" -> prepared.get)

      val result = json.as[SubmissionData]

      result.preparedEnglish mustBe submission.preparedEnglish
    }

    "preserve preparedEnglish when explicitly supplied" in {
      val preparedSdesSubmission = PreparedSdesSubmission(
        fileName = "file.zip",
        owner = "owner",
        objectStorePath = "/sdes/file.zip",
        checksum = "md5",
        contentLength = 100
      )

      val submission = data(isWelsh = false, preparedEnglish = Some(preparedSdesSubmission))

      val json = Json.toJson(submission).as[JsObject] + ("prepared" -> JsString("legacy value"))

      val result = json.as[SubmissionData]

      result.preparedEnglish mustBe submission.preparedEnglish
    }

    "generate notification audit tags when missing" in {
      val json = Json.toJson(data(isWelsh = true)).as[JsObject] - "auditTags"

      val result = json.as[SubmissionData]

      result.auditTags mustBe AuditTags.missing("/senior-accounting-officer/notification")
    }

    "generate certificate audit tags when missing" in {
      val json = Json.toJson(data(SubmissionKind.Certificate, isWelsh = true)).as[JsObject] - "auditTags"

      val result = json.as[SubmissionData]

      result.auditTags mustBe AuditTags.missing("/senior-accounting-officer/certificate")
    }

    "preserve auditTags when explicitly supplied" in {
      val submission = data(isWelsh = true)

      val result = Json.toJson(submission).as[SubmissionData]

      result.auditTags mustBe submission.auditTags
    }

    "reject non-object JSON" in {
      Json.fromJson[SubmissionData](JsString("invalid")) mustBe JsError("Expected submission object")
    }

    "reject missing kind when auditTags is also missing" in {
      val json = Json.toJson(data(isWelsh = true)).as[JsObject] - "kind" - "auditTags"

      Json.fromJson[SubmissionData](json) mustBe JsError("Missing required submission field: kind")
    }
  }
}
