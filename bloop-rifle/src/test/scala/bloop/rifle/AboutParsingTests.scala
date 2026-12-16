package bloop.rifle

import bloop.rifle.BloopRifle.{BloopServerRuntimeInfo, BloopServerStatus, ParsingFailed}
import com.eed3si9n.expecty.Expecty.expect

class AboutParsingTests extends munit.FunSuite {

  // As printed by `bloop about --json`
  private val json =
    """{
      |  "bloopVersion": "2.0.20",
      |  "jvmVersion": "17.0.17",
      |  "javaHome": "/jvm/17",
      |  "pid": 4242,
      |  "uptimeMillis": 123456,
      |  "connectedBspClients": 3,
      |  "runningCompilations": 1,
      |  "someFutureField": [1, 2]
      |}""".stripMargin

  private val text =
    """bloop v2.0.20
      |
      |Using Scala v2.12.20 and Zinc v1.13.1
      |Running on Java JDK v17.0.17 (/jvm/17)
      |  -> Supports debugging user code, Java Debug Interface (JDI) is available.
      |Maintained by the Scala Center and the community.
      |""".stripMargin

  private val info = BloopServerRuntimeInfo(BloopVersion("2.0.20"), 17, "/jvm/17")

  test("parses the JSON form, ignoring unknown fields") {
    val status = VersionUtil.parseBloopAboutJson(json)
    expect(
      status == Some(
        BloopServerStatus(info, Some(4242L), Some(123456L), Some(3), Some(1))
      )
    )
  }

  test("the JSON parser rejects the text form and garbage") {
    expect(VersionUtil.parseBloopAboutJson(text).isEmpty)
    expect(VersionUtil.parseBloopAboutJson("").isEmpty)
    expect(VersionUtil.parseBloopAboutJson("{\"bloopVersion\": 2}").isEmpty)
  }

  test("uses the JSON form when the server knows it, without asking for the text") {
    var textAsked = false
    val res = BloopRifle.statusFrom(
      aboutJson = () => (0, json),
      aboutText = () => { textAsked = true; (0, text) }
    )
    expect(res.map(_.runtimeInfo) == Right(info))
    expect(res.toOption.flatMap(_.connectedBspClients) == Some(3))
    expect(!textAsked)
  }

  test("falls back to the text form for servers that don't know --json") {
    val res = BloopRifle.statusFrom(
      aboutJson = () => (1, ""), // older servers reject the unknown option
      aboutText = () => (0, text)
    )
    expect(res == Right(BloopServerStatus(info, None, None, None, None)))
  }

  test("reports a reply that can't be parsed in either form") {
    val res = BloopRifle.statusFrom(() => (0, "garbled"), () => (0, "garbled too"))
    expect(res == Left(ParsingFailed("garbled too")))
  }
}
