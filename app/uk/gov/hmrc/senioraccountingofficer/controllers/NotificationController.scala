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

import play.api.i18n.I18nSupport
import play.api.mvc.{Action, AnyContent, ControllerComponents}
import uk.gov.hmrc.senioraccountingofficer.controllers.actions.{EnsureCorrelationIdAction, IdentifierAction}
import uk.gov.hmrc.senioraccountingofficer.models.pdfs.DocumentLanguage
import uk.gov.hmrc.senioraccountingofficer.models.requests.NotificationRequest
import uk.gov.hmrc.senioraccountingofficer.models.submission.{AuditTags, SubmissionData, SubmissionKind}
import uk.gov.hmrc.senioraccountingofficer.services.submission.SubmissionService

import scala.concurrent.ExecutionContext

import javax.inject.{Inject, Provider}

class NotificationController @Inject() (
    cc: ControllerComponents,
    identify: IdentifierAction,
    ensureCorrelationId: EnsureCorrelationIdAction,
    submissions: Provider[SubmissionService]
)(using ExecutionContext)
    extends BaseController(cc)
    with I18nSupport {
  def postNotificationWithFaultTolerance: Action[String] =
    (identify andThen ensureCorrelationId).async(parse.tolerantText) { implicit request =>
      val isWelsh = request.lang.code == DocumentLanguage.Welsh.code

      ValidateRequest.as[NotificationRequest] { payload =>
        submissions
          .get()
          .submit(
            SubmissionData.notification(
              subscriptionId = request.saoSubscriptionId,
              correlationId = getCorrelationId,
              request = payload,
              auditTags = AuditTags.from(path = request.path, hc = hc),
              isWelsh = isWelsh
            )
          )
      }
    }

  def getStateOfWorkItem(idempotencyKey: String): Action[AnyContent] =
    (identify andThen ensureCorrelationId).async { implicit request =>
      submissions.get().status(request.saoSubscriptionId, SubmissionKind.Notification, idempotencyKey)
    }
}
