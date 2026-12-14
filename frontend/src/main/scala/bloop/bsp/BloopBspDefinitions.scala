package bloop.bsp

import ch.epfl.scala.bsp.Uri

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import jsonrpc4s.Endpoint

object BloopBspDefinitions {
  final case class BloopExtraBuildParams(
      ownsBuildFiles: Option[Boolean],
      clientClassesRootDir: Option[Uri],
      semanticdbVersion: Option[String],
      supportedScalaVersions: Option[List[String]],
      javaSemanticdbVersion: Option[String],
      enableBestEffortMode: Option[Boolean],
      javaSemanticdbOrganization: Option[String] = None
  )

  object BloopExtraBuildParams {
    val empty: BloopExtraBuildParams = BloopExtraBuildParams(
      ownsBuildFiles = None,
      clientClassesRootDir = None,
      semanticdbVersion = None,
      supportedScalaVersions = None,
      javaSemanticdbVersion = None,
      enableBestEffortMode = None,
      javaSemanticdbOrganization = None
    )

    implicit val codec: JsonValueCodec[BloopExtraBuildParams] =
      JsonCodecMaker.makeWithRequiredCollectionFields
  }

  final case class StopClientCachingParams(originId: String)
  object StopClientCachingParams {
    implicit val codec: JsonValueCodec[StopClientCachingParams] =
      JsonCodecMaker.makeWithRequiredCollectionFields
  }

  final val ScalaCompileReportKind = "scala-compile-report"
  case class ScalaCompileReport(
      errors: Int,
      warnings: Int,
      isCompilationNoop: Boolean,
      compilationHashes: Map[String, Int]
  )

  object ScalaCompileReport {
    implicit val codec: JsonValueCodec[ScalaCompileReport] =
      JsonCodecMaker.makeWithRequiredCollectionFields
  }

  object stopClientCaching
      extends Endpoint[StopClientCachingParams, Unit]("bloop/stopClientCaching")(
        StopClientCachingParams.codec,
        Endpoint.unitCodec
      )
}
