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
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.mockito.ArgumentMatchers.{any, eq as meq, isNull}
import org.mockito.Mockito.{verify, when}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{Eventually, ScalaFutures}
import org.scalatest.matchers.must.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.mockito.MockitoSugar
import play.api.http.Status.{INTERNAL_SERVER_ERROR, NO_CONTENT}
import uk.gov.hmrc.http.{HeaderCarrier, HttpResponse}
import uk.gov.hmrc.objectstore.client.play.PlayObjectStoreClient
import uk.gov.hmrc.objectstore.client.{Object as ObjectStoreObject, *}
import uk.gov.hmrc.senioraccountingofficer.connectors.SdesConnector
import uk.gov.hmrc.senioraccountingofficer.models.documentum.{
  DocumentumCompany,
  DocumentumPackageContext,
  SubmissionType
}
import uk.gov.hmrc.senioraccountingofficer.services.documentum.{DocumentumMetadataXmlGenerator, DocumentumZipBuilder}
import uk.gov.hmrc.senioraccountingofficer.utils.SubscriptionIdHash

import scala.concurrent.{ExecutionContext, Future}

import java.time.format.DateTimeFormatter
import java.time.{Instant, LocalDate, ZoneOffset}

class DocumentumPackageServiceSpec
    extends AnyWordSpec
    with Matchers
    with MockitoSugar
    with ScalaFutures
    with Eventually
    with BeforeAndAfterAll {

  override given patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(25, Millis))

  private given ActorSystem      = ActorSystem("DocumentumPackageServiceSpec")
  private given Materializer     = Materializer(summon[ActorSystem])
  private given ExecutionContext = summon[ActorSystem].dispatcher
  private given HeaderCarrier    = HeaderCarrier()

  private val objectStoreClient = mock[PlayObjectStoreClient]
  private val zipBuilder        = mock[DocumentumZipBuilder]
  private val sdesConnector     = mock[SdesConnector]
  private val service           = new DocumentumPackageService(
    metadataXmlGenerator = new DocumentumMetadataXmlGenerator(),
    zipBuilder = zipBuilder,
    objectStoreClient = objectStoreClient,
    sdesConnector = sdesConnector
  )

  override def afterAll(): Unit = {
    summon[ActorSystem].terminate()
    super.afterAll()
  }

  "packageAndSubmit" must {
    "return available once the PDF is uploaded and notify SDES in the background - English" in {
      when(
        objectStoreClient.putObject(
          path = meq(expectedPdfPath),
          content = meq(generatedPdfSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/pdf")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedPdfPath, 1, Md5Hash("hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        objectStoreClient.getObject[Source[ByteString, NotUsed]](
          path = meq(expectedPdfPath),
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(Future.successful(Some(stagedPdfObject)))
      when(zipBuilder.build(any[Source[ByteString, ?]](), any(), any(), any()))
        .thenReturn(zipSource)
      when(
        objectStoreClient.putObject(
          path = meq(expectedZipPath),
          content = meq(zipSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/zip")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedZipPath, 100, Md5Hash("zip-hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        sdesConnector.notifyFileReady(
          meq(expectedFileName),
          meq(owner),
          meq(expectedZipPath.asUri),
          meq("zip-hash"),
          meq(100L)
        )(using any())
      )
        .thenReturn(Future.successful(HttpResponse(NO_CONTENT)))

      val result = service.packageAndSubmit(context, generatedPdfSource, false).futureValue

      result.packageAvailable mustBe true
      result.fileName mustBe Some(expectedFileName)
      verify(sdesConnector, org.mockito.Mockito.timeout(5000)).notifyFileReady(
        meq(expectedFileName),
        meq(owner),
        meq(expectedZipPath.asUri),
        meq("zip-hash"),
        meq(100L)
      )(using any())
    }

    "return available once the PDF is uploaded and notify SDES in the background - Welsh" in {
      when(
        objectStoreClient.putObject(
          path = meq(expectedPdfPathWelsh),
          content = meq(generatedPdfSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/pdf")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedPdfPathWelsh, 1, Md5Hash("hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        objectStoreClient.getObject[Source[ByteString, NotUsed]](
          path = meq(expectedPdfPathWelsh),
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(Future.successful(Some(stagedPdfObject)))
      when(zipBuilder.build(any[Source[ByteString, ?]](), any(), any(), any()))
        .thenReturn(zipSource)
      when(
        objectStoreClient.putObject(
          path = meq(expectedZipPathWelsh),
          content = meq(zipSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/zip")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedZipPathWelsh, 100, Md5Hash("zip-hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        sdesConnector.notifyFileReady(
          meq(expectedFileNameWelsh),
          meq(owner),
          meq(expectedZipPathWelsh.asUri),
          meq("zip-hash"),
          meq(100L)
        )(using any())
      )
        .thenReturn(Future.successful(HttpResponse(NO_CONTENT)))

      val result = service.packageAndSubmit(context, generatedPdfSource, true).futureValue

      result.packageAvailable mustBe true
      result.fileName mustBe Some(expectedFileNameWelsh)
      verify(sdesConnector, org.mockito.Mockito.timeout(5000)).notifyFileReady(
        meq(expectedFileNameWelsh),
        meq(owner),
        meq(expectedZipPathWelsh.asUri),
        meq("zip-hash"),
        meq(100L)
      )(using any())
    }

    "return available when SDES rejects the background notification - English" in {
      when(
        objectStoreClient.putObject(
          path = meq(expectedPdfPath),
          content = meq(generatedPdfSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/pdf")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedPdfPath, 1, Md5Hash("hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        objectStoreClient.getObject[Source[ByteString, NotUsed]](
          path = meq(expectedPdfPath),
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(Future.successful(Some(stagedPdfObject)))
      when(zipBuilder.build(any[Source[ByteString, ?]](), any(), any(), any()))
        .thenReturn(zipSource)
      when(
        objectStoreClient.putObject(
          path = meq(expectedZipPath),
          content = meq(zipSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/zip")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedZipPath, 100, Md5Hash("zip-hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        sdesConnector.notifyFileReady(
          meq(expectedFileName),
          meq(owner),
          meq(expectedZipPath.asUri),
          meq("zip-hash"),
          meq(100L)
        )(using any())
      )
        .thenReturn(Future.successful(HttpResponse(INTERNAL_SERVER_ERROR)))

      val result = service.packageAndSubmit(context, generatedPdfSource, false).futureValue

      result.packageAvailable mustBe true
      result.fileName mustBe Some(expectedFileName)
    }

    "return available when SDES rejects the background notification - Welsh" in {
      when(
        objectStoreClient.putObject(
          path = meq(expectedPdfPathWelsh),
          content = meq(generatedPdfSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/pdf")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedPdfPathWelsh, 1, Md5Hash("hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        objectStoreClient.getObject[Source[ByteString, NotUsed]](
          path = meq(expectedPdfPathWelsh),
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(Future.successful(Some(stagedPdfObject)))
      when(zipBuilder.build(any[Source[ByteString, ?]](), any(), any(), any()))
        .thenReturn(zipSource)
      when(
        objectStoreClient.putObject(
          path = meq(expectedZipPathWelsh),
          content = meq(zipSource),
          retentionPeriod = meq(RetentionPeriod.OneWeek),
          contentType = meq(Some("application/zip")),
          contentMd5 = isNull,
          owner = meq(owner)
        )(using any(), any())
      ).thenReturn(
        Future.successful(
          ObjectSummaryWithMd5(expectedZipPathWelsh, 100, Md5Hash("zip-hash"), Instant.parse("2026-07-28T12:00:00Z"))
        )
      )
      when(
        sdesConnector.notifyFileReady(
          meq(expectedFileNameWelsh),
          meq(owner),
          meq(expectedZipPathWelsh.asUri),
          meq("zip-hash"),
          meq(100L)
        )(using any())
      )
        .thenReturn(Future.successful(HttpResponse(INTERNAL_SERVER_ERROR)))

      val result = service.packageAndSubmit(context, generatedPdfSource, true).futureValue

      result.packageAvailable mustBe true
      result.fileName mustBe Some(expectedFileNameWelsh)
    }
  }

  private val owner                 = "senior-accounting-officer"
  private val saoSubscriptionId     = "XASAO1234567890"
  private val expectedDate          = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE)
  private val expectedFileName      = s"${expectedDate}_NOT0123456789_SAO_Notification_OFFICIAL_SENSITIVE.zip"
  private val expectedZipPath       = Path.Directory("/sdes/NOT0123456789/").file(expectedFileName)
  private val expectedFileNameWelsh = s"${expectedDate}_NOT0123456789_SAO_Notification_OFFICIAL_SENSITIVE_cy.zip"
  private val expectedZipPathWelsh  = Path.Directory("/sdes/NOT0123456789/").file(expectedFileNameWelsh)
  private val expectedPdfPath       = Path
    .Directory(s"/senior-accounting-officer/${SubscriptionIdHash.hex(saoSubscriptionId)}/")
    .file("NOT0123456789_SAO_Notification.pdf")
  private val expectedPdfPathWelsh = Path
    .Directory(s"/senior-accounting-officer/${SubscriptionIdHash.hex(saoSubscriptionId)}/")
    .file("NOT0123456789_SAO_Notification_cy.pdf")
  private val generatedPdfSource = Source.single(ByteString("generated-pdf"))
  private val zipSource          = Source.single(ByteString("zip"))
  private val stagedPdfObject    = ObjectStoreObject(
    expectedPdfPath,
    Source.single(ByteString("retrieved-pdf")),
    ObjectMetadata("application/pdf", 13, Md5Hash("hash"), Instant.parse("2026-07-28T12:00:00Z"), Map.empty)
  )
  private val context =
    DocumentumPackageContext(
      submissionId = "NOT0123456789",
      submissionType = SubmissionType.Notification,
      saoSubscriptionId = saoSubscriptionId,
      customerId = None,
      nominatedCompany = DocumentumCompany(utr = "1234567890", name = "Test Ltd", crn = Some("AB123456"))
    )
}
