package bloop.data

case class JavaSemanticdbSettings(
    semanticDBVersion: String,
    organization: String = JavaSemanticdbSettings.DefaultOrganization
)
object JavaSemanticdbSettings {
  val DefaultOrganization: String = "com.sourcegraph"
}
case class ScalaSemanticdbSettings(semanticDBVersion: String, supportedScalaVersions: List[String])
case class SemanticdbSettings(
    javaSemanticdbSettings: Option[JavaSemanticdbSettings],
    scalaSemanticdbSettings: Option[ScalaSemanticdbSettings]
)
