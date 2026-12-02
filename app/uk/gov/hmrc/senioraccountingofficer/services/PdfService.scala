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

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.{Source, StreamConverters}
import org.apache.pekko.util.ByteString
import play.api.Logger
import play.api.i18n.{Lang, Messages, MessagesApi}
import uk.gov.hmrc.senioraccountingofficer.models.dps.NominatedCompany
import uk.gov.hmrc.senioraccountingofficer.models.requests.{CompanyStatus, CompanyType}
import uk.gov.hmrc.senioraccountingofficer.services.PdfService.*
import uk.gov.hmrc.senioraccountingofficer.utils.OpenHtmlToPdfService
import uk.gov.hmrc.senioraccountingofficer.views.html.{CertificatePdfView, NotificationPdfView}

import scala.collection.mutable.ListBuffer
import scala.concurrent.{ExecutionContext, Future, blocking}
import java.io.{PipedInputStream, PipedOutputStream}
import java.time.{LocalDate, LocalDateTime}
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

class PdfService @Inject() (
    openHtmlToPdfService: OpenHtmlToPdfService,
    notificationPdfTemplate: NotificationPdfView,
    certificatePdfTemplate: CertificatePdfView,
    messagesApi: MessagesApi
)(implicit val ec: ExecutionContext, actorSystem: ActorSystem) {

  def generateNotificationPdf(notification: Notification, isWelsh: Boolean): Source[ByteString, ?] = {
    given Messages = messagesApi.preferred(Seq(Lang(if isWelsh then "cy" else "en")))
    
    val html = notificationPdfTemplate(notification).toString
    openHtmlToPdfService.builderFor(html).asSource
  }

  def generateCertificatePdf(
      certificate: Certificate
  ): Source[ByteString, ?] = {
    val messages = messagesApi.preferred(Seq(Lang("en")))
    val html     = certificatePdfTemplate(certificate, messages).toString
    
    // Temp as unrelated but needed to supply implicit
    val isWelsh = false

    given Messages = messagesApi.preferred(Seq(Lang(if isWelsh then "cy" else "en")))

    val html = certificatePdfTemplate(certificate).toString
    openHtmlToPdfService.builderFor(html).asSource
  }

}

object PdfService {

  val certDateTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy h:mma", Locale.ENGLISH)

  def dateFormatter(using messages: Messages): DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", messages.lang.locale)
  def dateTimeFormatter(using messages: Messages): DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy h:mma", messages.lang.locale)

  def companyNoun(count: Int): String = if count == 1 then "company" else "companies"

  final case class Certificate(
      subscriptionId: String,
      subscriptionCreationDateTime: String,
      nominatedCompany: NominatedCompany,
      submissionId: String,
      submissionDateTime: String,
      saoName: String,
      saoDeclarationName: String,
      saoEmail: String,
      submitterName: Option[String],
      companies: Seq[Certificate.Row],
      additionalInformation: Option[String] = None
  )

  object Certificate {
    final case class Row(
                          companyName: String,
                          utr: String,
                          crn: String,
                          companyType: CompanyType,
                          status: CompanyStatus,
                          financialYearEndDate: LocalDate,
                          qualifiedRegimes: TaxRegimes = TaxRegimes(),
                          additionalInformation: Option[String] = None
    )

    object Row {
      extension (row: Row) {
        def qualifiedRegimesAsText: String = {
          val regimes = row.qualifiedRegimes
          val builder = ListBuffer[String]()

          if regimes.corporationTax then builder.append("Corporation Tax")
          if regimes.vat then builder.append("VAT")
          if regimes.paye then builder.append("PAYE")
          if regimes.insurancePremiumTax then builder.append("Insurance Premium Tax")
          if regimes.stampDutyLandTax then builder.append("Stamp Duty Land Tax")
          if regimes.stampDutyReserveTax then builder.append("Stamp Duty Reserve Tax")
          if regimes.petroleumRevenueTax then builder.append("Petroleum Revenue Tax")
          if regimes.customsDuties then builder.append("Customs Duties")
          if regimes.exciseDuties then builder.append("Excise Duties")
          if regimes.bankLevy then builder.append("Bank Levy")
          builder.mkString(", ")
        }

        def toNotificationRow(
            index: Int
        ): Notification.Row = Notification.Row(
          row.companyName.replace("$index", index.toString),
          row.utr,
          row.crn,
          row.companyType,
          row.status,
          row.financialYearEndDate
        )
      }
    }

    extension (cert: Certificate) {
      def qualified: Seq[Certificate.Row] =
        cert.companies.filter(_.qualifiedRegimes.isQualified)

      def unqualified: Seq[Certificate.Row] =
        cert.companies.filterNot(_.qualifiedRegimes.isQualified)
    }
  }

  final case class SaoTenure(name: String, startDate: Option[LocalDate] = None, endDate: Option[LocalDate] = None)

  final case class Notification(
                                 subscriptionId: String,
                                 subscriptionCreationDateTime: LocalDateTime,
                                 nominatedCompany: NominatedCompany,
                                 submissionDateTime: LocalDateTime,
                                 submissionId: String,
                                 saoHistory: Seq[SaoTenure],
                                 companies: Seq[Notification.Row],
                                 additionalInformation: Option[String] = None
  )

  object Notification {
    final case class Row(
        companyName: String,
        utr: String,
        crn: String,
        companyType: CompanyType,
        status: CompanyStatus,
        financialYearEndDate: LocalDate
    )

    extension (row: Row) {
      def toCertificateRow(
          index: Int,
          qualifiedRegimes: TaxRegimes = TaxRegimes(),
          additionalInformation: Option[String] = None
      ): Certificate.Row = Certificate.Row(
        row.companyName.replace("$index", index.toString),
        row.utr,
        row.crn,
        row.companyType,
        row.status,
        row.financialYearEndDate,
        qualifiedRegimes,
        additionalInformation
      )
    }
  }

  final case class TaxRegimes(
      corporationTax: Boolean = false,
      vat: Boolean = false,
      paye: Boolean = false,
      insurancePremiumTax: Boolean = false,
      stampDutyLandTax: Boolean = false,
      stampDutyReserveTax: Boolean = false,
      petroleumRevenueTax: Boolean = false,
      customsDuties: Boolean = false,
      exciseDuties: Boolean = false,
      bankLevy: Boolean = false
  )

  object TaxRegimes {
    extension (regimes: TaxRegimes) {
      def isQualified: Boolean =
        regimes.corporationTax ||
          regimes.vat
          ||
          regimes.paye
          ||
          regimes.insurancePremiumTax
          ||
          regimes.stampDutyLandTax || regimes.stampDutyReserveTax || regimes.petroleumRevenueTax || regimes.customsDuties || regimes.exciseDuties || regimes.bankLevy
    }
  }

  val logger: Logger = Logger(PdfService.getClass)

  extension (builder: PdfRendererBuilder) {
    def asSource(using system: ActorSystem): Source[ByteString, ?] = StreamConverters
      .fromInputStream(() => {
        given blockingEc: ExecutionContext =
          system.dispatchers.lookup("pekko.stream.materializer.blocking-io-dispatcher")

        val pos = new PipedOutputStream

        // Set the output stream
        builder.toStream(pos)

        Future {
          blocking {
            // Run the conversion
            builder.run()
          }
        }.onComplete { _ =>
          pos.close()
        }
        new PipedInputStream(pos)
      })
  }

}
