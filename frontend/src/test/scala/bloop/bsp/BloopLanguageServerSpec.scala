package bloop.bsp

import java.io.ByteArrayOutputStream

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration._

import bloop.engine.ExecutionContext
import bloop.task.Task

import com.github.plokhotnyuk.jsoniter_scala.core.JsonReader
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.core.JsonWriter
import jsonrpc4s._
import monix.reactive.Observable

object BloopLanguageServerSpec extends bloop.testing.BaseSuite {
  private implicit val stringCodec: JsonValueCodec[String] = new JsonValueCodec[String] {
    def decodeValue(in: JsonReader, default: String): String = in.readString(default)
    def encodeValue(x: String, out: JsonWriter): Unit = out.writeVal(x)
    def nullValue: String = ""
  }

  private object TestEndpoint extends Endpoint[String, String]("test/echo")

  private def eventually(condition: => Boolean): Boolean = {
    val deadline = 10.seconds.fromNow
    while (!condition && deadline.hasTimeLeft()) Thread.sleep(10)
    condition
  }

  test("completed requests are not retained") {
    val logger = scribe.Logger("BloopLanguageServerSpec")
    val scheduler = ExecutionContext.ioScheduler
    val blocker = Promise[Unit]()
    val services = BloopRpcServices.empty(logger).requestAsync(TestEndpoint) {
      case "block" => Task.fromFuture(blocker.future).map(_ => Right("done"))
      case "fail" => Task.raiseError(new RuntimeException("expected failure"))
      case other => Task.now(Right(other))
    }
    val client = BloopLanguageClient.fromOutputStream(new ByteArrayOutputStream, logger)
    val server = new BloopLanguageServer(Observable.never, client, services, scheduler, logger)
    def send(id: Int, param: String) = {
      val params = Some(RawJson.toJson(param))
      val request = Request(TestEndpoint.method, params, RequestId(id), Map.empty)
      server.handleRequest(request).runAsync(scheduler)
    }

    val running = send(0, "block")
    (1 to 50).foreach(id => Await.result(send(id, "ok"), 10.seconds))
    Await.result(send(51, "fail"), 10.seconds)

    // Only the request that is still running can be cancelled, so only that one is kept
    assert(eventually(server.activeClientRequests.size == 1))

    blocker.success(())
    Await.result(running, 10.seconds)
    assert(eventually(server.activeClientRequests.size == 0))
  }
}
