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

package uk.gov.hmrc.senioraccountingofficer.controllers.v1

import play.api.Logging
import play.api.i18n.I18nSupport
import play.api.libs.json.Json
import play.api.mvc.{Action, ControllerComponents}
import uk.gov.hmrc.senioraccountingofficer.controllers.actions.{EnsureCorrelationIdAction, IdentifierAction}
import uk.gov.hmrc.senioraccountingofficer.controllers.{BaseController, ValidateRequest}
import uk.gov.hmrc.senioraccountingofficer.models.ApiError
import uk.gov.hmrc.senioraccountingofficer.models.ApiError.*
import uk.gov.hmrc.senioraccountingofficer.models.notification.*
import uk.gov.hmrc.senioraccountingofficer.models.pdfs.DocumentLanguage
import uk.gov.hmrc.senioraccountingofficer.models.requests.NotificationRequest
import uk.gov.hmrc.senioraccountingofficer.models.submission.AuditTags
import uk.gov.hmrc.senioraccountingofficer.services.v1.NotificationService
import uk.gov.hmrc.senioraccountingofficer.services.v1.NotificationService.PostNotificationResponse.*

import scala.concurrent.ExecutionContext

import javax.inject.Inject

class NotificationController @Inject() (
    cc: ControllerComponents,
    identify: IdentifierAction,
    ensureCorrelationId: EnsureCorrelationIdAction,
    notificationService: NotificationService
)(implicit ec: ExecutionContext)
    extends BaseController(cc)
    with Logging
    with I18nSupport {

  def postNotification(): Action[String] = (identify andThen ensureCorrelationId).async(parse.tolerantText) {
    implicit request =>
      val isWelsh = request.lang.code == DocumentLanguage.Welsh.code

      ValidateRequest.as[NotificationRequest] { notificationRequest =>
        notificationService
          .postNotification(
            subscriptionId = request.saoSubscriptionId,
            request = notificationRequest,
            auditTags = AuditTags.from(path = request.path, hc = hc),
            isWelsh = isWelsh
          )
          .map {
            case Success(notificationId) =>
              Ok(Json.toJson(NotificationResponse(notificationId)))
            case Misalignment(downstreamService) =>
              logger.warn(s"[Notification][$downstreamService][BadRequest][CorrelationId=$getCorrelationId]")
              InternalServerError(Json.toJson(ApiError(reason = Reason.DOWNSTREAM_SERVICE_MISALIGNMENT)))
            case MalformedResponse(downstreamService) =>
              logger.warn(s"[Notification][$downstreamService][MalformedResponse][CorrelationId=$getCorrelationId]")
              InternalServerError(Json.toJson(ApiError(reason = Reason.DOWNSTREAM_SERVICE_MISALIGNMENT)))
            case DownstreamUnauthorised(downstreamService) =>
              logger.warn(s"[Notification][$downstreamService][Unauthorised][CorrelationId=$getCorrelationId]")
              InternalServerError(Json.toJson(ApiError(reason = Reason.SERVICE_MISCONFIGURATION)))
            case DownstreamForbidden(downstreamService) =>
              logger.warn(s"[Notification][$downstreamService][Forbidden][CorrelationId=$getCorrelationId]")
              InternalServerError(Json.toJson(ApiError(reason = Reason.SERVICE_MISCONFIGURATION)))
            case DownstreamServiceError(downstreamService) =>
              logger.warn(
                s"[Notification][$downstreamService][DownstreamInternalServerError][CorrelationId=$getCorrelationId]"
              )
              BadGateway(Json.toJson(ApiError(reason = Reason.DOWNSTREAM_SERVICE_ERROR)))
            case DownstreamServiceUnavailable(downstreamService) =>
              logger.warn(s"[Notification][$downstreamService][ServiceUnavailable][CorrelationId=$getCorrelationId]")
              BadGateway(Json.toJson(ApiError(reason = Reason.DOWNSTREAM_SERVICE_UNAVAILABLE)))
            case UnknownFailure(downstreamService, status) =>
              logger.warn(s"[Notification][$downstreamService][CorrelationId=$getCorrelationId][Status=$status]")
              BadGateway(Json.toJson(ApiError(reason = Reason.DOWNSTREAM_SERVICE_MISALIGNMENT)))
          }
      }
  }
}
