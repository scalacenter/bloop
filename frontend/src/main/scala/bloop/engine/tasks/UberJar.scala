package bloop.engine.tasks

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

import scala.collection.JavaConverters._
import scala.collection.mutable

import bloop.io.AbsolutePath

private[tasks] object UberJar {
  def isMultiRelease(path: AbsolutePath): Boolean = {
    val jar = new JarFile(path.toFile, false)
    try
      Option(jar.getManifest).exists(m =>
        "true".equalsIgnoreCase(m.getMainAttributes.getValue("Multi-Release"))
      )
    finally jar.close()
  }
}

// Stream the classpath in order, retaining only fingerprints and mergeable resources.
private[tasks] final class UberJar(jar: JarOutputStream, uber: Boolean) {
  private val seen = mutable.Set("META-INF/MANIFEST.MF")
  private val classes = mutable.Map.empty[String, (AbsolutePath, Array[Byte])]
  private val services = mutable.LinkedHashMap.empty[String, mutable.LinkedHashSet[String]]
  private val reference = new ByteArrayOutputStream()
  private val buffer = new Array[Byte](32768)
  private val digest = MessageDigest.getInstance("SHA-256")

  def addArchive(root: AbsolutePath, multi: Boolean): Unit = {
    val archive = new JarFile(root.toFile, false)
    try
      archive.entries().asScala.filterNot(_.isDirectory).foreach { entry =>
        add(entry.getName, root, entry.getTime, multi)(archive.getInputStream(entry))
      }
    finally archive.close()
  }

  private def exclude(name: String, multi: Boolean): Boolean = {
    val upper = name.toUpperCase(Locale.ROOT)
    val metadata = upper.stripPrefix("META-INF/")
    val signature = upper.startsWith("META-INF/") && !metadata.contains("/") &&
      (metadata.startsWith("SIG-") || List(".SF", ".RSA", ".DSA", ".EC").exists(metadata.endsWith))
    signature || upper == "META-INF/MANIFEST.MF" || upper == "META-INF/INDEX.LIST" ||
    name == "module-info.class" ||
    (name.startsWith("META-INF/versions/") && (!multi || name.endsWith("/module-info.class")))
  }

  def add(name: String, root: AbsolutePath, time: Long, multi: Boolean)(
      open: => InputStream
  ): Unit = {
    if (
      name.contains("\\") || name.contains(":") || name.contains('\u0000') ||
      name.split("/", -1).exists(part => part.isEmpty || part == "." || part == "..")
    )
      throw new IOException(s"Unsafe JAR entry '$name' in $root")

    if (uber && exclude(name, multi)) return
    val isClass = uber && name.endsWith(".class")
    val service = uber && name.startsWith("META-INF/services/")
    val config = uber && name == "reference.conf"
    val fresh = !seen(name)
    if (!fresh && !isClass) return
    val in = open
    try {
      val descriptor = if (service) new ByteArrayOutputStream() else null
      if (fresh && !service && !config) start(name, time)
      var count = in.read(buffer)
      while (count != -1) {
        if (isClass) digest.update(buffer, 0, count)
        if (service) descriptor.write(buffer, 0, count)
        else if (config) reference.write(buffer, 0, count)
        else if (fresh) jar.write(buffer, 0, count)
        count = in.read(buffer)
      }
      if (service) {
        val providers = services.getOrElseUpdate(name, mutable.LinkedHashSet.empty[String])
        descriptor
          .toString("UTF-8")
          .split("[\r\n]")
          .iterator
          .map(_.takeWhile(_ != '#').trim)
          .filter(_.nonEmpty)
          .foreach(providers += _)
      } else if (config) reference.write('\n')
      else if (fresh) jar.closeEntry()
      if (isClass) {
        val hash = digest.digest()
        val (first, original) = classes.getOrElseUpdate(name, (root, hash))
        if (!MessageDigest.isEqual(original, hash))
          throw new IOException(
            s"Conflicting class '$name' in '$first' and '$root'. Resolve the runtime classpath conflict before packaging."
          )
      }
    } finally in.close()
  }

  private def start(name: String, time: Long): Unit = {
    var slash = name.indexOf('/')
    while (slash >= 0) {
      val directory = name.substring(0, slash + 1)
      if (seen.add(directory)) {
        jar.putNextEntry(new JarEntry(directory))
        jar.closeEntry()
      }
      slash = name.indexOf('/', slash + 1)
    }
    seen += name
    val entry = new JarEntry(name)
    if (time >= 0) entry.setTime(time)
    jar.putNextEntry(entry)
  }

  def finish(): Unit = {
    services.foreach {
      case (name, providers) =>
        start(name, -1)
        jar.write(providers.mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8))
        jar.closeEntry()
    }
    if (reference.size() > 0) {
      start("reference.conf", -1)
      reference.writeTo(jar)
      jar.closeEntry()
    }
  }
}
