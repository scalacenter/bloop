---
id: server-reference
title: Build Server Reference
sidebar_label: Build Server
---

The build server is at the core of bloop. It runs in the background and is the
responsible for scheduling and running client actions.

Bloop's build server is a long-running process designed to provide the fastest
compilation possible to users. As such, users are responsible for managing its
lifecycle and minimizing the amount of times it's restarted.

<blockquote class="grab-attention">
Discovering and running <b>JUnit 5</b> (Jupiter) tests requires the build server to run on
<b>JDK 17 or newer</b>, because Bloop discovers them with the JUnit Platform launcher (which targets
Java 17). The native CLI is unaffected. On older JVMs JUnit 5 discovery is skipped with a warning.
</blockquote>

## Start the build server

At the end of the day, the build server is an artifact in Maven Central.
However, the recommended way of starting the server is via the `bloop start`
invocation.

`bloop start` is an OS-independent way of starting the server that abstracts
over some of the messy details of running a JVM application with the right
configuration. For example, `bloop start`:

1. Finds a JDK to use on your system or downloads a JDK if it's not available.
1. Runs the server with the JVM options configured via `BLOOP_JAVA_OPTS`
   environment variable or `bloop.java-opts` property, see
   [custom Java options](#custom-java-options).
1. Makes sure that the server is running it connects to that specific server.

<blockquote class="grab-attention">
If you are integrating your tool with bloop and want to install and start the server
<i>automatically</i> in the background, you can use Bloop's built-in <a href="bloop-rifle">bloop rifle</a>.
</blockquote>

### `bloop start`

#### Usage

```bash
Usage: bloop start [options]
Starts a Bloop instance, if none is running

Help options:
  --usage            Print usage and exit
  -h, -help, --help  Print help message and exit

Other options:
  -v, --verbose                     Increase verbosity (can be specified multiple times)
  -q, --quiet                       Decrease verbosity
  --progress                        Use progress bars
  --home, --home-directory string?
  --java-home path                  Set the Java home directory
  -j, --jvm jvm-name                Use a specific JVM, such as `14`, `adopt:11`, or `graalvm:21`, or `system`
  -f, --force
```

### Custom Java options

By default, Bloop server when run via the native launcher is configured to use:

```
  "-Xss4m",
  "-XX:MaxInlineLevel=20", // Specific option for faster C2, ignored by GraalVM
  "-XX:+UseZGC", // ZGC returns unused memory back to the OS, so Bloop does not occupy so much memory if unused
  "-XX:ZUncommitDelay=30",
  "-XX:ZCollectionInterval=5",
  "-XX:+IgnoreUnrecognizedVMOptions", // Do not fail if an non-standard (-X, -XX) VM option is not recognized.
  "-Dbloop.ignore-sig-int=true"
```

Update the `BLOOP_JAVA_OPTS` env variable or `bloop.java-opts` property to
configure custom Java options that should be used when starting a new Bloop
server. For example, use this to increase the memory to Bloop.

```bash
export BLOOP_JAVA_OPTS="-Xmx16G -XX:+UseZGC -Xss4m"
```

Note that `BLOOP_JAVA_OPTS` *replaces* the default options above: setting only `-Xmx16G`
there drops ZGC and the others. To *add* options to the defaults instead, use the
`BLOOP_EXTRA_JAVA_OPTS` env variable or `bloop.extra-java-opts` property. Its options are
appended to the defaults, or to `BLOOP_JAVA_OPTS` when that is set too:

```bash
export BLOOP_EXTRA_JAVA_OPTS="-Xmx16G"
```

### Client timeouts (bloop-rifle)

Clients that start Bloop through bloop-rifle (the `bloop` CLI, Scala CLI) wait a fixed time
for the server to answer. The `BLOOP_RIFLE_EXTRA_TIMEOUT` env variable (for example `30s`)
adds to all of these waits, which helps on slow or loaded machines. The former,
Scala CLI-specific name `SCALA_CLI_EXTRA_TIMEOUT` still works and is used when
`BLOOP_RIFLE_EXTRA_TIMEOUT` is not set. Programs using bloop-rifle can also set the timeouts
directly in `BloopRifleConfig` (`timeout`, `startCheckTimeout`, `initTimeout`, `aboutTimeout`,
`startTimeoutMargin`).

### Portable analysis (opt-in)

By default, the incremental compilation analysis Bloop persists next to a project's outputs
(`<out>/<name>-analysis.bin`) contains absolute paths. Moving a workspace to a different location
(a Docker build, a CI checkout, a `git worktree`) therefore turns the first compile there into a
full compile, even when no source changed.

Set `-Dbloop.analysis.portable=true` in `BLOOP_JAVA_OPTS` to persist analysis files with paths
relative to well-known roots: `${BASE}` (the workspace), `${CSR_CACHE}` (the coursier cache),
`${IVY_HOME}`, `${SBT_BOOT}` and `${JAVA_HOME}`. The option governs both writing and reading, so
set it wherever a portable analysis is produced and wherever it is consumed. Files written
without the option keep loading either way.

To reuse a build elsewhere, ship both the analysis file and the `bloop-internal-classes`
directory found under the project's `out` directory, keeping the same layout relative to the
workspace. Notes and limitations:

- `IVY_HOME` (`~/.ivy2`), `SBT_BOOT` (`~/.sbt/boot`) and `JAVA_HOME` (the server's JVM) are
  heuristics. Add or override roots with `-Dbloop.analysis.roots=KEY=/path,KEY2=/path`.
- Paths outside every root stay absolute and are not portable.
- Sharing analysis files between different operating systems is not supported.
- With the option off, a portable analysis is ignored and a full compile follows, which rewrites
  the file with absolute paths.
- An analysis whose roots cannot be resolved on the current machine is ignored with a warning,
  a full compile follows, and the file stays on disk until the next successful compile replaces it.
- Positions of previously reported warnings are not rewritten, so diagnostics replayed to
  editors can point at the old location until the affected files are recompiled.

### Class file hard links (opt-in)

Bloop keeps the class files of a project in a read-only directory under
`<out>/bloop-internal-classes` and gives every connected client its own classes directory. By
default Bloop copies class files between these directories. Set
`-Dbloop.classes.hardlinks=true` in `BLOOP_JAVA_OPTS` to use hard links instead. The option
takes effect after a server restart.

With the option on, the client directories Bloop owns (under `<out>/bloop-bsp-clients-classes`,
used by Metals and the CLI) and the read-only directory of the next compilation are filled with
hard links to the existing class files, so keeping them in sync costs no data writes and no
extra disk space. Directories a client owns (a client that passes `clientClassesRootDir` or
`ownsBuildFiles` in the BSP `build/initialize` data) and resources keep being copied. Linking
requires both directories to be on the same file system; a file that cannot be linked is
copied instead.

A linked file is shared, so a process that rewrites a class file in place inside a client
directory Bloop owns also changes Bloop's internal copy, which later compilations and every
other client use. Delete the file and write a new one instead. Turning the option off does not
replace links that already exist, so delete the directories under `bloop-bsp-clients-classes`
as well.

### Custom Java home

By default Bloop CLI will try to find JDK 17 and up on your system, if it's not
possible it will download a JDK 17 from the internet. If you want to use a
different JDK, please make sure that JAVA_HOME is set correctly or use
`--java-home` option.

```bash
bloop start --java-home "/Library/Java/JavaVirtualMachines/jdk1.8.0_111.jdk"
```

The `java` binary should exist in `$JAVA_HOME/bin/java`. The Bloop server will
not start correctly if the `javaHome` field points directly to the `java`
binary.

## Automatic management of the server

Depending on your operating system, there exist several solutions that allow you
to start, stop, restart and inspect the status of the build server at any time.

Both the Bloop CLI and the Bloop Rifle, the tool used by build clients to
connect to Bloop via BSP, will start the server if it's not running and connect
to it.

You can exit the server by running `bloop exit` from the CLI. You can also kill
it with `kill`, the Activity Monitor in your machine or `htop`.

## One server per user

The server listens on a Unix domain socket inside a daemon directory, which
also holds its `lock` and `pid` files and its log (`output`). By default the
daemon directory is:

| OS      | Daemon directory                              |
| ------- | --------------------------------------------- |
| Linux   | `~/.local/share/scalacli/bloop/daemon`        |
| macOS   | `~/Library/Caches/ScalaCli/bloop/daemon`      |
| Windows | `%LOCALAPPDATA%\ScalaCli\data\bloop\daemon`   |

The Bloop CLI and Metals both use this directory, so they share one server.
Because it lives in the user's home, every user on a machine gets their own
server automatically. On Linux and macOS, Bloop creates the directory readable
only by its owner and refuses to start if other users have access to it.

To run a separate server, point the CLI at another directory with
`--daemon-dir`:

```bash
bloop start --daemon-dir /path/to/dir
bloop --daemon-dir /path/to/dir compile my-project
bloop exit --daemon-dir /path/to/dir
```

## Graceful exit

`bloop exit` (the Nailgun `exit` / `ng-stop` command) stops the server at once, whatever
its clients are doing. Programs that share one server between several clients can ask for
a graceful exit instead:

```
exit --graceful [--timeout <duration>] [--reason <text>]
```

The server then refuses new compile requests (BSP clients get a JSON-RPC error with code
`-32001` and the message "Bloop server is shutting down (graceful exit in progress); retry
once it has exited"), waits until no compilation is running, at most `--timeout` (30 seconds
by default; `30s`, `2m` or a number of seconds), and exits. Idle connections don't delay it.
The exit code tells how it went:

| Exit code | Meaning                                                              |
| --------- | -------------------------------------------------------------------- |
| 0         | No compilation was running anymore when the server exited            |
| 2         | The wait limit passed while compilations were running, exit forced   |
| 1         | Invalid arguments, the server keeps running                          |

Connected BSP clients get a `build/showMessage` warning before the server exits, which
includes the `--reason` text if one was given. Servers that predate this option exit at
once when they receive it, as with a plain `exit`.

## Slow commands in server logs

The server writes a line to its output when a Nailgun command (`about`, `compile`,
`bsp`…) waited at least 1 second between being received and starting to run, or ran
at least 10 seconds (for `bsp` sessions, only the wait counts):

```
Nailgun command 'about' waited 1520 ms before starting, ran 12 ms
```

Change the thresholds with the `bloop.nailgun.slow-wait-threshold` and
`bloop.nailgun.slow-run-threshold` properties (for example
`BLOOP_EXTRA_JAVA_OPTS="-Dbloop.nailgun.slow-wait-threshold=200ms"`). The time Nailgun itself
spends before handing the command to Bloop is not included.

## Ignore exceptions in server logs

Bloop uses Nailgun, which sometimes prints exceptions in your server logs such
as:

```
Unable to load nailgun-version.properties.
NGServer [UNKNOWN] started on local socket /home/user/.local/share/scalacli/bloop/daemon/socket.
[W] Internal error in session
java.io.EOFException
	at java.base/java.io.DataInputStream.readInt(DataInputStream.java:397)
	at com.martiansoftware.nailgun.NGCommunicator.readCommandContext(NGCommunicator.java:140)
	at com.martiansoftware.nailgun.NGSession.run(NGSession.java:197)
```

You can safely ignore these warnings and exceptions.
