package bloop.engine

import bloop.CompilerCache
import bloop.cli.CommonOptions
import bloop.cli.ExitStatus
import bloop.data.ClientInfo
import bloop.data.WorkspaceSettings
import bloop.engine.caches.ResultsCache
import bloop.engine.caches.SourceGeneratorCache
import bloop.engine.caches.StateCache
import bloop.engine.tasks.compilation.CompileGatekeeper
import bloop.io.Paths
import bloop.logging.DebugFilter
import bloop.logging.Logger
import bloop.task.Task

import sbt.internal.inc.BloopComponentCompiler

/**
 * Represents the state for a given build.
 *
 * It is aggressively cached by bloop so that operations that target a build can reuse
 * the state that has already been created before. The state is immutable and allows different
 * builds to change common values utilized by all the bloop operations.
 *
 * @param build The build with which the state is associated.
 * @param results The results cache that contains all the analysis file for a build.
 * @param compilerCache The cache that has pointers to hot compilers (shared across other states).
 * @param commonOptions The environment options necessary for input and output.
 * @param status The status in which the state is currently.
 * @param logger The logger that is used and is associated with a given build.
 */
final case class State private[engine] (
    build: Build,
    results: ResultsCache,
    compilerCache: CompilerCache,
    sourceGeneratorCache: SourceGeneratorCache,
    client: ClientInfo,
    pool: ClientPool,
    commonOptions: CommonOptions,
    status: ExitStatus,
    logger: Logger
) {
  /* TODO: Improve the handling and merging of different status. Use the status to report errors. */
  def mergeStatus(newStatus: ExitStatus): State =
    this.copy(status = ExitStatus.merge(status, newStatus))
}

object State {
  private[bloop] val stateCache: StateCache = StateCache.empty
  private var singleCompilerCache: CompilerCache = null
  private def getCompilerCache(logger: Logger): CompilerCache = synchronized {
    if (singleCompilerCache != null) singleCompilerCache.withLogger(logger)
    else {
      val componentsDir = Paths.getCacheDirectory("components")
      val provider = BloopComponentCompiler.getComponentProvider(componentsDir)
      singleCompilerCache = new CompilerCache(provider, logger)
      singleCompilerCache
    }
  }

  /**
   * Evicts the in-memory state of every deleted build, including the last
   * successful results that compilations share across clients.
   */
  private[bloop] def evictDeletedBuilds(): List[bloop.io.AbsolutePath] = {
    val evicted = stateCache.removeDeletedBuilds()
    evicted.foreach { build =>
      build.loadedProjects.foreach { loaded =>
        CompileGatekeeper.clearSuccessfulResult(loaded.project)
      }
      ResultsCache.forgetCleanedOrphanDirs(build.loadedProjects.map(_.project.out))
    }
    evicted.map(_.origin)
  }

  private[bloop] def forTests(
      build: Build,
      compilerCache: CompilerCache,
      sourceGeneratorCache: SourceGeneratorCache,
      logger: Logger
  ): State = {
    val opts = CommonOptions.default
    val cwd = opts.workingPath
    val clientInfo = ClientInfo.CliClientInfo(useStableCliDirs = true, () => true)
    val results = ResultsCache.load(build, cwd, cleanOrphanedInternalDirs = true, logger)
    State(
      build,
      results,
      compilerCache,
      sourceGeneratorCache,
      clientInfo,
      NoPool,
      opts,
      ExitStatus.Ok,
      logger
    )
  }

  def apply(
      build: Build,
      client: ClientInfo,
      pool: ClientPool,
      opts: CommonOptions,
      logger: Logger
  ): State = {
    val cwd = opts.workingPath
    val results = ResultsCache.load(build, cwd, cleanOrphanedInternalDirs = true, logger)
    val compilerCache = getCompilerCache(logger)
    val sourceGeneratorCache = SourceGeneratorCache.empty
    State(
      build,
      results,
      compilerCache,
      sourceGeneratorCache,
      client,
      pool,
      opts,
      ExitStatus.Ok,
      logger
    )
  }

  /**
   * Loads an state active for the given configuration directory.
   *
   * @param configDir The configuration directory to load a state for.
   * @param pool The pool of listeners that are connected to this client.
   * @param opts The common options associated with the state.
   * @param logger The logger to be used to instantiate the state.
   * @return An state (cached or not) associated with the configuration directory.
   */
  def loadActiveStateFor(
      configDir: bloop.io.AbsolutePath,
      client: ClientInfo,
      pool: ClientPool,
      opts: CommonOptions,
      logger: Logger,
      clientSettings: Option[WorkspaceSettings] = None
  ): Task[State] = {
    val cached = State.stateCache.loadState(
      configDir,
      client,
      pool,
      opts,
      logger,
      State(_, client, pool, opts, logger),
      clientSettings
    )

    cached.map(_.copy(pool = pool, client = client, commonOptions = opts, logger = logger))
  }

  implicit class XState(val s: State) extends AnyVal {
    def withTrace(t: Throwable): State = { s.logger.trace(t); s }
    def withDebug(msg: String)(implicit log: DebugFilter): State = { s.logger.debug(msg); s }
    def withInfo(msg: String): State = { s.logger.info(msg); s }
    def withWarn(msg: String): State = { s.logger.warn(msg); s }
    def withError(msg: String): State = withError(msg, ExitStatus.UnexpectedError)
    def withError(msg: String, t: Throwable): State =
      withError(msg, ExitStatus.UnexpectedError).withTrace(t)
    def withError(msg: String, status: ExitStatus): State = {
      s.logger.error(msg)
      s.mergeStatus(status)
    }
  }
}
