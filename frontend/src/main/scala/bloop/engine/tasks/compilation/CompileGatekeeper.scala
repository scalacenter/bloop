package bloop.engine.tasks.compilation

import java.util.concurrent.ConcurrentHashMap

import scala.annotation.tailrec

import bloop.Compiler
import bloop.UniqueCompileInputs
import bloop.data.ClientInfo
import bloop.data.Project
import bloop.engine.Dag
import bloop.engine.caches.LastSuccessfulResult
import bloop.logging.DebugFilter
import bloop.logging.Logger
import bloop.logging.LoggerAction
import bloop.reporter.ReporterAction
import bloop.task.Task
import bloop.tracing.BraveTracer

import monix.execution.atomic.AtomicBoolean
import monix.reactive.Observable

object CompileGatekeeper {
  private implicit val filter: DebugFilter = DebugFilter.Compilation
  import bloop.engine.tasks.compilation.CompileDefinitions._

  private[bloop] final case class RunningCompilation(
      traversal: CompileTraversal,
      usedLastSuccessful: LastSuccessfulResult,
      isUnsubscribed: AtomicBoolean,
      mirror: Observable[Either[ReporterAction, LoggerAction]],
      client: ClientInfo
  )

  /* -------------------------------------------------------------------------------------------- */

  private val runningCompilations = new ConcurrentHashMap[UniqueCompileInputs, RunningCompilation]()
  private val lastSuccessfulResults = new ConcurrentHashMap[ProjectId, LastSuccessfulResult]()

  /** Called before checking that a classes directory exists. For tests only. */
  @volatile private[bloop] var classesDirCheckHook: () => Unit = () => ()

  /* -------------------------------------------------------------------------------------------- */

  def findRunningCompilationAtomically(
      inputs: BundleInputs,
      bundle: SuccessfulCompileBundle,
      client: ClientInfo,
      compile: SuccessfulCompileBundle => CompileTraversal,
      tracer: BraveTracer
  ): (RunningCompilation, CanBeDeduplicated) =
    tracer.trace("Finding compilation atomically.") { tracer =>
      import bundle.logger
      val projectId = inputs.project.uniqueId

      /*
       * The file system is accessed before locking the maps: `compute` locks a bin of the map,
       * so that IO would make unrelated compilations whose keys share a bin wait. Only map
       * updates happen inside `compute`. If another compilation registered a new last
       * successful result in between, what was read from the file system is stale, and we
       * start over.
       */
      @tailrec
      def attempt(): (RunningCompilation, CanBeDeduplicated) = {
        val seenLastSuccessful = lastSuccessfulResults.get(projectId)
        val initialLastSuccessful =
          initializeLastSuccessful(inputs, bundle, seenLastSuccessful, tracer)

        var deduplicate = true
        var stale = false
        val running = runningCompilations.compute(
          bundle.uniqueInputs,
          (_: UniqueCompileInputs, running: RunningCompilation) => {
            if (running == null) {
              val mostRecentSuccessful = lastSuccessfulResults.compute(
                projectId,
                (_: String, previousResultOrNull: LastSuccessfulResult) =>
                  if (previousResultOrNull ne seenLastSuccessful) {
                    stale = true
                    previousResultOrNull
                  } else initialLastSuccessful
              )
              if (stale) null // leaves the map unchanged
              else {
                deduplicate = false
                scheduleCompilation(inputs, bundle, client, compile, mostRecentSuccessful, tracer)
              }
            } else running
          }
        )

        if (stale) {
          logger.debug(
            s"Last successful result changed meanwhile, trying again:${bundle.uniqueInputs}"
          )
          attempt()
        } else {
          if (deduplicate)
            tracer.trace(
              "Found matching compilation",
              ("uniqueInputs", bundle.uniqueInputs.toString)
            )(_ => ())
          else
            logger.debug(s"no running compilation found starting new one:${bundle.uniqueInputs}")
          (running, deduplicate)
        }
      }

      attempt()
    }

  def disconnectDeduplicationFromRunning(
      inputs: UniqueCompileInputs,
      runningCompilation: RunningCompilation,
      logger: Logger,
      tracer: BraveTracer
  ): Unit = {
    tracer.trace(
      "disconnectDeduplicationFromRunning",
      ("uniqueInputs", inputs.toString)
    ) { _ =>
      logger.debug(s"Disconnected deduplication from running compilation:${inputs}")
      runningCompilation.isUnsubscribed.compareAndSet(false, true)
      runningCompilations.remove(inputs, runningCompilation); ()
    }
  }

  /**
   * The last successful result a new compilation starts from: the most recent one, or the one
   * of the bundle, unless its classes directory is gone or the last result was empty. Accesses
   * the file system, so must not be called while a map is locked.
   */
  private def initializeLastSuccessful(
      inputs: BundleInputs,
      bundle: SuccessfulCompileBundle,
      previousOrNull: LastSuccessfulResult,
      tracer: BraveTracer
  ): LastSuccessfulResult =
    tracer.trace(s"initialize last successful") { _ =>
      import bundle.logger
      import inputs.project
      val result = Option(previousOrNull).getOrElse(bundle.lastSuccessful)
      classesDirCheckHook()
      if (!result.classesDir.exists) {
        logger.debug(
          s"Ignoring analysis for ${project.name}, directory ${result.classesDir} is missing"
        )
        LastSuccessfulResult.empty(inputs.project)
      } else if (bundle.latestResult == Compiler.Result.Empty) {
        logger.debug(s"Ignoring existing analysis for ${project.name}, last result was empty")
        LastSuccessfulResult
          .empty(inputs.project)
          // Replace classes dir, counter and populating with values from previous for correctness
          .copy(
            classesDir = result.classesDir,
            populatingProducts = result.populatingProducts
          )
      } else {
        logger.debug(
          s"Using successful result for ${project.name} associated with ${result.classesDir}"
        )
        result
      }
    }

  /**
   * Schedules a unique compilation for the given inputs.
   *
   * This compilation can be deduplicated by other clients that have the same
   * inputs. The call-site ensures that only one compilation can exist for the
   * same inputs for a period of time. Called while `runningCompilations` is locked,
   * so it only builds the (lazy) compilation task.
   */
  private def scheduleCompilation(
      inputs: BundleInputs,
      bundle: SuccessfulCompileBundle,
      client: ClientInfo,
      compile: SuccessfulCompileBundle => CompileTraversal,
      mostRecentSuccessful: LastSuccessfulResult,
      tracer: BraveTracer
  ): RunningCompilation = {
    import bundle.logger
    import inputs.project

    logger.debug(s"Scheduling compilation for ${project.name}...")

    val isUnsubscribed = AtomicBoolean(false)
    // Replace client-specific last successful with the most recent result
    val newBundle = bundle.copy(lastSuccessful = mostRecentSuccessful)
    val compileAndUnsubscribe = tracer.trace("compile and unsubscribe") { _ =>
      compile(newBundle)
        .doOnFinish(_ => Task(logger.observer.onComplete()))
        .map { result =>
          // Unregister deduplication atomically and register last successful if any
          tracer.trace("process result atomically") { _ =>
            processResultAtomically(
              result,
              project,
              bundle.uniqueInputs,
              isUnsubscribed,
              logger,
              tracer
            )
          } // Without memoization, there is no deduplication
        }
        .memoize
    }

    RunningCompilation(
      compileAndUnsubscribe,
      mostRecentSuccessful,
      isUnsubscribed,
      bundle.mirror,
      client
    )
  }

  private def processResultAtomically(
      resultDag: Dag[PartialCompileResult],
      project: Project,
      oinputs: UniqueCompileInputs,
      isAlreadyUnsubscribed: AtomicBoolean,
      logger: Logger,
      tracer: BraveTracer
  ): Dag[PartialCompileResult] = {

    def cleanUpAfterCompilationError[T](result: T): T =
      tracer.trace("cleaning after compilation error") { _ =>
        if (!isAlreadyUnsubscribed.get) {
          // Remove running compilation if host compilation hasn't unsubscribed (maybe it's blocked)
          logger.debug(
            s"Remove running compilation if host compilation hasn't unsubscribed (maybe it's blocked):${oinputs}"
          )
          runningCompilations.remove(oinputs)
        }

        result
      }

    // Unregister deduplication atomically and register last successful if any
    PartialCompileResult.mapEveryResult(resultDag) {
      case s: PartialSuccess =>
        val processedResult = s.result.map { (result: ResultBundle) =>
          result.successful match {
            case None =>
              tracer.trace("cleaning after compilation error") { _ =>
                cleanUpAfterCompilationError(result)
              }
            case Some(res) =>
              tracer.trace("unregister deduplication and register successful") { _ =>
                unregisterDeduplicationAndRegisterSuccessful(project, oinputs, res, logger)
              }
          }
          result
        }

        /**
         * This result task must only be run once and thus needs to be
         * memoized for correctness reasons. The result task can be called
         * several times by the compilation engine driving the execution.
         */
        s.copy(result = processedResult.memoize)

      case result =>
        tracer.trace("cleaning after compilation error") { _ =>
          cleanUpAfterCompilationError(result)
        }
    }
  }

  /**
   * Removes the deduplication and registers the last successful compilation
   * atomically. When registering the last successful compilation, we make sure
   * that the old last successful result is deleted if its count is 0, which
   * means it's not being used by anyone.
   */
  private def unregisterDeduplicationAndRegisterSuccessful(
      project: Project,
      oracleInputs: UniqueCompileInputs,
      successful: LastSuccessfulResult,
      logger: Logger
  ): Unit = {
    runningCompilations.compute(
      oracleInputs,
      (_: UniqueCompileInputs, _: RunningCompilation) => {
        logger.debug("Unregister deduplication and registered successfully")
        lastSuccessfulResults.compute(project.uniqueId, (_, _) => successful)
        null
      }
    )

    logger.debug(
      s"Recording new last successful request for ${project.name} associated with ${successful.classesDir}"
    )

    ()
  }

  /**
   * Returns the most recent successful result for a project, if any. It is
   * registered when a target finishes compiling, before its `taskFinish` is
   * emitted, so read endpoints can consult it instead of the per-connection
   * state (which only observes new results at the end of the compile request).
   */
  def latestSuccessfulResult(project: Project): Option[LastSuccessfulResult] =
    Option(lastSuccessfulResults.get(project.uniqueId))

  // Expose clearing mechanism so that it can be invoked in the tests and community build runner
  private[bloop] def clearSuccessfulResults(): Unit = {
    lastSuccessfulResults.synchronized {
      lastSuccessfulResults.clear()
    }
  }

  // Drop the cached last successful result for a single project so a clean fully resets it.
  private[bloop] def clearSuccessfulResult(project: Project): Unit = {
    lastSuccessfulResults.remove(project.uniqueId)
    ()
  }
}
