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

import cats.data.EitherT
import play.api.http.Status.*
import play.api.libs.json.*
import uk.gov.hmrc.http.{HeaderCarrier, HttpResponse}
import uk.gov.hmrc.senioraccountingofficer.connectors.{CertificateConnector, CrmmConnector, GetSubscriptionConnector}
import uk.gov.hmrc.senioraccountingofficer.models.crmm.{RetrieveCustomerRequest, RetrieveCustomerResponse}
import uk.gov.hmrc.senioraccountingofficer.models.documentum.DocumentumPackageContext
import uk.gov.hmrc.senioraccountingofficer.models.dps.{
  CertificateDpsRequest,
  CertificateDpsResponse,
  GetSubscriptionDpsResponse
}
import uk.gov.hmrc.senioraccountingofficer.models.requests.CertificateRequest
import uk.gov.hmrc.senioraccountingofficer.models.submission.AuditTags
import uk.gov.hmrc.senioraccountingofficer.services.submission.SubmissionAuditSender
import uk.gov.hmrc.senioraccountingofficer.services.v1.CertificateService.*
import uk.gov.hmrc.senioraccountingofficer.services.v1.CertificateService.DownstreamService.*
import uk.gov.hmrc.senioraccountingofficer.services.v1.CertificateService.PostCertificateResponse.*
import uk.gov.hmrc.senioraccountingofficer.services.{EmailService, PdfService}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

import java.time.{LocalDateTime, ZoneId}
import javax.inject.Inject

import CertificateRequest.*

class CertificateService @Inject() (
    getSubscriptionConnector: GetSubscriptionConnector,
    crmmConnector: CrmmConnector,
    certificateConnector: CertificateConnector,
    documentumPackageService: DocumentumPackageService,
    pdfService: PdfService,
    emailService: EmailService,
    audit: SubmissionAuditSender
)(using ExecutionContext) {

  def postCertificate(
      subscriptionId: String,
      request: CertificateRequest,
      auditTags: AuditTags = AuditTags.missing(path = "/senior-accounting-officer/certificate"),
      isWelsh: Boolean
  )(using
      hc: HeaderCarrier
  ): Future[PostCertificateResponse] = {
    for {
      dpsSubscription <- getSubscriptionDps(subscriptionId)
      customerId <- retrieveCrmmCustomerId(dpsSubscription.nominatedCompany.crn, dpsSubscription.nominatedCompany.utr)
      requestWithCustomerId = request.toCertificateDpsRequest(customerId)
      dpsResult <- postCertificateDps(subscriptionId, requestWithCustomerId)
      _         <- EitherT.right[PostCertificateResponse with Failure](
        audit.certificate(
          subscriptionId = subscriptionId,
          request = request,
          reference = dpsResult.certificateRef,
          customerId = customerId,
          tags = auditTags
        )
      )
      submissionDateTime = LocalDateTime.now(ukTimeZone)
      _ <- EitherT.right[PostCertificateResponse with Failure](
        sendCertificateConfirmationEmail(dpsSubscription, dpsResult.certificateRef, requestWithCustomerId)
      )
      _ <- packageAndSubmitDocumentumFile(
        subscriptionId,
        dpsSubscription,
        dpsResult.certificateRef,
        submissionDateTime,
        request,
        customerId,
        isWelsh
      )
    } yield Success(certificateReference = dpsResult.certificateRef)
  }.merge

  private def getSubscriptionDps(
      subscriptionId: String
  )(using HeaderCarrier): EitherT[Future, PostCertificateResponse with Failure, GetSubscriptionDpsResponse] = {
    EitherT(
      getSubscriptionConnector
        .getSubscription(subscriptionId)
        .map {
          case HttpResponse(OK, body, _) =>
            Try(Json.parse(body).as[GetSubscriptionDpsResponse]).toEither.left
              .map { _ =>
                MalformedResponse(Subscription)
              }
          case HttpResponse(BAD_REQUEST, _, _)           => Left(Misalignment(Subscription))
          case HttpResponse(UNAUTHORIZED, _, _)          => Left(DownstreamUnauthorised(Subscription))
          case HttpResponse(FORBIDDEN, _, _)             => Left(DownstreamForbidden(Subscription))
          case HttpResponse(INTERNAL_SERVER_ERROR, _, _) => Left(DownstreamServiceError(Subscription))
          case HttpResponse(SERVICE_UNAVAILABLE, _, _)   => Left(DownstreamServiceUnavailable(Subscription))
          case HttpResponse(status, _, _)                => Left(UnknownFailure(Subscription, status))
        }
    )
  }

  private def retrieveCrmmCustomerId(
      crn: Option[String],
      utr: String
  )(using HeaderCarrier): EitherT[Future, PostCertificateResponse with Failure, Option[String]] = {
    val request = RetrieveCustomerRequest(crn, Some(utr))
    EitherT(
      crmmConnector
        .retrieveCustomer(request)
        .map {
          case HttpResponse(OK, body, _)                 => parseCrmmResponse(body)
          case HttpResponse(BAD_REQUEST, _, _)           => Left(Misalignment(CRMM))
          case HttpResponse(INTERNAL_SERVER_ERROR, _, _) => Left(DownstreamServiceError(CRMM))
          case HttpResponse(UNAUTHORIZED, _, _)          => Left(DownstreamUnauthorised(CRMM))
          case HttpResponse(FORBIDDEN, _, _)             => Left(DownstreamForbidden(CRMM))
          case HttpResponse(SERVICE_UNAVAILABLE, _, _)   => Left(DownstreamServiceUnavailable(CRMM))
          case HttpResponse(NOT_FOUND, _, _)             => Left(Misalignment(CRMM))
          case HttpResponse(status, _, _)                => Left(UnknownFailure(CRMM, status))
        }
    )
  }

  private def parseCrmmResponse(body: String): Either[PostCertificateResponse with Failure, Option[String]] = {
    Try(
      Json
        .parse(body)
        .as[RetrieveCustomerResponse]
    ).toEither match {
      case Left(_)         => Left(MalformedResponse(CRMM))
      case Right(customer) =>
        customer match {
          case RetrieveCustomerResponse(None)             => Right(None)
          case RetrieveCustomerResponse(Some(customerId)) => Right(Some(customerId))
          case _                                          => Left(MalformedResponse(CRMM))
        }
    }
  }

  private def postCertificateDps(subscriptionId: String, request: CertificateDpsRequest)(using
      HeaderCarrier
  ): EitherT[Future, PostCertificateResponse with Failure, CertificateDpsResponse] = {
    EitherT(certificateConnector.postCertificate(subscriptionId, request).map {
      case HttpResponse(CREATED, body, _) =>
        Try(Json.parse(body).validate[CertificateDpsResponse].asEither).toEither.flatten.left
          .map(_ => MalformedResponse(DPS))
      case HttpResponse(BAD_REQUEST, _, _)           => Left(Misalignment(DPS))
      case HttpResponse(UNAUTHORIZED, _, _)          => Left(DownstreamUnauthorised(DPS))
      case HttpResponse(FORBIDDEN, _, _)             => Left(DownstreamForbidden(DPS))
      case HttpResponse(INTERNAL_SERVER_ERROR, _, _) => Left(DownstreamServiceError(DPS))
      case HttpResponse(SERVICE_UNAVAILABLE, _, _)   => Left(DownstreamServiceUnavailable(DPS))
      case HttpResponse(status, _, _)                => Left(UnknownFailure(DPS, status))
    })
  }

  private def sendCertificateConfirmationEmail(
      dpsSubscription: GetSubscriptionDpsResponse,
      certificateReference: String,
      request: CertificateDpsRequest
  )(using HeaderCarrier): Future[Unit] = {
    val contacts =
      dpsSubscription.contacts
        .map { contact => (contact.name, contact.email) }
        .distinctBy { case (_, email) => email }
    val saoName  = request.saoName
    val saoEmail = request.saoEmail
    request.submitterName match {
      case Some(submitterName) =>
        val emailRequestsContacts = contacts.map { case (contactName, contactEmail) =>
          emailService.sendSubmitterCertificateEmail(
            email = contactEmail,
            contactName = contactName,
            referenceId = certificateReference,
            submitterName = submitterName,
            saoName = saoName
          )
        }
        val emailRequestSao = emailService.sendSubmitterSaoCertificateEmail(
          email = saoEmail,
          saoName = saoName,
          submitterName = submitterName,
          referenceId = certificateReference
        )
        Future.sequence(emailRequestSao :: emailRequestsContacts).map(_ => ())
      case None =>
        val sendSaoEmail = emailService.sendSaoCertificateEmail(
          email = request.saoEmail,
          contactName = request.saoName,
          saoName = request.saoName,
          referenceId = certificateReference
        )
        val contactEmailRequests = contacts.collect {
          case (contactName, email) if email != request.saoEmail =>
            emailService.sendSaoContactCertificateEmail(
              email = email,
              contactName = contactName,
              referenceId = certificateReference,
              saoName = request.saoName
            )
        }
        Future.sequence(sendSaoEmail :: contactEmailRequests).map(_ => ())

    }
  }

  private def packageAndSubmitDocumentumFile(
      subscriptionId: String,
      dpsSubscription: GetSubscriptionDpsResponse,
      certificateReference: String,
      submissionDateTime: LocalDateTime,
      request: CertificateRequest,
      customerId: Option[String],
      isWelsh: Boolean
  )(using
      HeaderCarrier
  ) =
    EitherT.right[PostCertificateResponse with Failure](
      documentumPackageService.packageAndSubmit(
        DocumentumPackageContext
          .certificate(certificateReference, subscriptionId, dpsSubscription.nominatedCompany, customerId),
        pdfService.generateCertificatePdf(
          request.toPdfCertificate(subscriptionId, dpsSubscription, certificateReference, submissionDateTime),
          isWelsh
        ),
        isWelsh = isWelsh
      )
    )
}

object CertificateService {
  private val ukTimeZone = ZoneId.of("Europe/London")

  enum DownstreamService {
    case Subscription, DPS, CRMM
  }
  sealed trait Failure
  enum PostCertificateResponse {
    case Success(certificateReference: String)                              extends PostCertificateResponse
    case Misalignment(downstreamService: DownstreamService)                 extends PostCertificateResponse with Failure
    case MalformedResponse(downstreamService: DownstreamService)            extends PostCertificateResponse with Failure
    case DownstreamUnauthorised(downstreamService: DownstreamService)       extends PostCertificateResponse with Failure
    case DownstreamForbidden(downstreamService: DownstreamService)          extends PostCertificateResponse with Failure
    case DownstreamServiceError(downstreamService: DownstreamService)       extends PostCertificateResponse with Failure
    case DownstreamServiceUnavailable(downstreamService: DownstreamService) extends PostCertificateResponse with Failure
    case UnknownFailure(downstreamService: DownstreamService, status: Int)  extends PostCertificateResponse with Failure
  }
}
