/****************************************************************
 * Copyright © 2026 Shuwari Africa Ltd.                         *
 *                                                              *
 * This file is licensed to you under the terms of the Apache   *
 * License Version 2.0 (the "License"); you may not use this    *
 * file except in compliance with the License. You may obtain   *
 * a copy of the License at:                                    *
 *                                                              *
 *     https://www.apache.org/licenses/LICENSE-2.0              *
 *                                                              *
 * Unless required by applicable law or agreed to in writing,   *
 * software distributed under the License is distributed on an  *
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, *
 * either express or implied. See the License for the specific  *
 * language governing permissions and limitations under the     *
 * License.                                                     *
 ****************************************************************/
package snx.sbt

import sbt.*
import sbt.Keys.artifact
import sbt.Keys.artifacts
import sbt.Keys.auxiliaryClassFiles
import sbt.Keys.baseDirectory
import sbt.Keys.compile
import sbt.Keys.concurrentRestrictions
import sbt.Keys.crossTarget
import sbt.Keys.definedTestDigests
import sbt.Keys.definedTestNames
import sbt.Keys.definedTests
import sbt.Keys.envVars
import sbt.Keys.excludeDependencies
import sbt.Keys.extraTestDigests
import sbt.Keys.fileConverter
import sbt.Keys.fork
import sbt.Keys.fullClasspath
import sbt.Keys.libraryDependencies
import sbt.Keys.loadedTestFrameworks
import sbt.Keys.moduleName
import sbt.Keys.onComplete
import sbt.Keys.organization
import sbt.Keys.packageBin
import sbt.Keys.packagedArtifacts
import sbt.Keys.resourceGenerators
import sbt.Keys.resourceManaged
import sbt.Keys.run
import sbt.Keys.runMain
import sbt.Keys.scalaVersion
import sbt.Keys.scalacOptions
import sbt.Keys.selectMainClass
import sbt.Keys.sourceDirectories
import sbt.Keys.sourceDirectory
import sbt.Keys.streams
import sbt.Keys.target
import sbt.Keys.test
import sbt.Keys.testFrameworks
import sbt.Keys.unmanagedResourceDirectories
import sbt.Keys.unmanagedSourceDirectories
import sbt.Keys.version
import sbt.internal.IncrementalTest
import sbt.io.Hash
import sbt.librarymanagement.Configurations.Runtime
import sbt.librarymanagement.InclExclRule
import sbt.librarymanagement.ModuleID
import sbt.librarymanagement.Platform
import sbt.plugins.JvmPlugin
import sbt.util.ActionCache
import sbt.util.BuildWideCacheConfiguration
import sbt.util.CacheLevelTag
import sbt.util.Digest
import sbt.util.Logger
import sjsonnew.BasicJsonProtocol.given
import xsbti.FileConverter
import xsbti.HashedVirtualFileRef

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.Manifest
import java.util.zip.ZipFile

import scala.scalanative.build.Build
import scala.scalanative.build.BuildTarget
import scala.scalanative.build.Config
import scala.scalanative.build.Discover
import scala.scalanative.build.Logger as NativeLogger
import scala.scalanative.build.NativeConfig
import scala.scalanative.testinterface.adapter.TestAdapter
import scala.scalanative.util.Scope
import scala.sys.process.Process
import scala.sys.process.ProcessLogger
import scala.util.Using

import snx.SNXError
import snx.sbt.SNXImports.*

/** sbt plugin for Scala Native projects: it adds the Scala Native compiler plugin and runtime dependencies, resolves
  * the native target platform, links the native binary, and routes `run`/`test` through it. See
  * [[SNXImports$ SNXImports]] for the settings and tasks it adds to `build.sbt`.
  */
object SNXPlugin extends AutoPlugin:

  override def requires: Plugins = JvmPlugin
  override def trigger: PluginTrigger = noTrigger

  val autoImport: SNXImports.type = SNXImports

  // The Scala Native 0.5 platform suffix - a `%%` dependency resolves as `<name>_native0.5_3`.
  final private val nativePlatform = "native0.5"

  // The Scala Native test entry point, linked as the main class of a test binary.
  final private val testMain = "scala.scalanative.testinterface.TestMain"

  // Serialises native links: a link writes the JVM-global target-triple system property, so concurrent links of
  // differing targets would corrupt one another.
  final private val linkTag = Tags.Tag("snx-link")

  // Test adapters opened by `loadedTestFrameworks`, closed when the enclosing sbt task completes.
  private val adapters = new AtomicReference[List[TestAdapter]](Nil)

  // Serialises vendored builds that resolve to the same cache key. The action cache de-duplicates SEQUENTIAL
  // identical-key builds, not CONCURRENT ones - N modules provisioning the same library on a cold cache each see a
  // miss and build it - so a per-key lock collapses them to one build, the rest reading the now-warm cache.
  private val buildLocks = new AtomicReference[Map[List[String], Object]](Map.empty)

  override def globalSettings: Seq[Setting[?]] = Seq(
    concurrentRestrictions += Tags.limit(linkTag, 1),
    onComplete := {
      val previous = onComplete.value
      () =>
        previous()
        adapters.getAndSet(Nil).foreach(_.close())
    }
  )

  override def buildSettings: Seq[Setting[?]] = Seq(
    SNX.target := SNX.host
  )

  override def projectSettings: Seq[Setting[?]] =
    nativeDependencies ++ Seq(
      Keys.platform := nativePlatform,
      SNX.runtime := Def.uncached {
        val clang = resolveClang(SNX.clang.value)
        resolveRuntime(SNX.target.value, Discover.targetTriple(clang), clang)
      },
      SNX.clang := None,
      SNX.clangPP := None,
      SNX.includeDirs := Seq.empty,
      SNX.libDirs := Seq.empty,
      SNX.deliverable := Deliverable.NIR,
      SNX.mode := Mode.default,
      SNX.gc := GC.default,
      SNX.lto := LTO.default,
      SNX.optimize := NativeConfig.empty.optimize,
      SNX.sanitizer := None,
      SNX.multithreading := None,
      SNX.modifiers := Seq.empty,
      SNX.dependencies := Seq.empty,
      SNX.flags := PartialFunction.empty,
      SNX.libraries := PartialFunction.empty,
      SNX.classified := false,
      libraryDependencies ++= SNX.dependencies.value.map(dependency => derive(SNX.target.value, dependency)),
      Compile / resourceGenerators += descriptorResource.taskValue
    ) ++ classifiedPublish ++
      inConfig(Compile)(relativization ++ nirProducts ++ pathSettings ++ nativeSettings(testConfig = false)) ++
      inConfig(Test)(relativization ++ nirProducts ++ pathSettings ++ nativeSettings(testConfig = true) ++ testSettings)

  // Add the Scala Native compiler plugin (JVM-pinned: it is a JVM plugin, not a native artefact) and the runtime
  // libraries, excluding the `_2.13`-cross standard libraries.
  private def nativeDependencies: Seq[Setting[?]] = Seq(
    libraryDependencies ++= {
      val org = "org.scala-native"
      val ver = BuildInfo.nativeVersion
      val standard = Seq("nativelib", "clib", "posixlib", "windowslib", "javalib", "auxlib")
      val runtime = (org %% "scala3lib" % s"${scalaVersion.value}+$ver") +: standard.map(org %% _ % ver)
      val plugin = compilerPlugin((org % "nscplugin" % ver).cross(CrossVersion.full)).platform(Platform.jvm)
      (plugin +: runtime) :+ (org %% "test-interface" % ver % Test)
    },
    excludeDependencies ++= {
      val suffix = s"_${nativePlatform}_2.13"
      Seq("nativelib", "clib", "posixlib", "windowslib", "javalib", "auxlib", "scalalib")
        .map(lib => InclExclRule("org.scala-native", lib + suffix))
    }
  )

  // Relativise NIR source positions so the compiled output embeds no absolute paths, per configuration.
  private def relativization: Seq[Setting[?]] = Seq(
    compile / scalacOptions += {
      val paths = sourceDirectories.value.map(_.getAbsolutePath.nn).mkString(";")
      s"-P:scalanative:positionRelativizationPaths:$paths"
    }
  )

  // NIR follows its JVM class through Zinc's incremental deletion and rollback, per configuration.
  private def nirProducts: Seq[Setting[?]] = Seq(
    auxiliaryClassFiles := Def.uncached(auxiliaryClassFiles.value :+ NirProducts)
  )

  // Inject the per-platform source and resource directories (`scalanative-<os>`/`-<os>-<arch>`,
  // `resources-<os>`/`-<os>-<arch>`) for the enclosing configuration; only the resolved target's contribute.
  private def pathSettings: Seq[Setting[?]] = Seq(
    unmanagedSourceDirectories ++= perPlatformDirs(sourceDirectory.value, "scalanative", SNX.target.value),
    unmanagedResourceDirectories ++= perPlatformDirs(sourceDirectory.value, "resources", SNX.target.value)
  )

  // The `<prefix>-<os>` and `<prefix>-<os>-<arch>` siblings under a configuration's source directory.
  private def perPlatformDirs(directory: File, prefix: String, target: TargetPlatform): Seq[File] =
    Seq(target.os.token, target.classifier).map(suffix => new File(directory, s"$prefix-$suffix"))

  // The native configuration, link, and `run` settings shared by the Compile and Test configurations.
  private def nativeSettings(testConfig: Boolean): Seq[Setting[?]] =
    configSettings(testConfig) ++ linkSettings(testConfig) ++ runSettings

  // Fold the resolved native configuration: the discovered toolchain base, the scalar settings, the propagated link
  // requirements (the project's own ownRequirements plus the link classpath's descriptors, de-duplicated), then the
  // platform-matched modifiers, applied last. The main link resolves the Runtime classpath, a test link the Test
  // classpath.
  private def configSettings(testConfig: Boolean): Seq[Setting[?]] = Seq(
    SNX.config := Def.uncached {
      val runtime = SNX.runtime.value
      val cross = SNX.target.value != SNX.host
      val clang = resolveClang(SNX.clang.value)
      val clangPP = resolveClangPP(SNX.clangPP.value)
      val mode = SNX.mode.value
      val base =
        discovered(clang, clangPP, SNX.includeDirs.value, SNX.libDirs.value, cross, runtime)
          .withMode(mode)
          .withGC(SNX.gc.value)
          .withLTO(SNX.lto.value)
          .withOptimize(SNX.optimize.value)
          .withSanitizer(SNX.sanitizer.value)
          .withMultithreading(SNX.multithreading.value)
      val scope = if testConfig then testConfigs else mainConfigs
      val libraries = SNX.libraries.value.applyOrElse(runtime, (_: NativeRuntime) => Seq.empty[NativeLibrary]).filter(visible(_, scope))
      val flags = SNX.flags.value.applyOrElse(runtime, (_: NativeRuntime) => Flags.empty)
      requireProvisioned(libraries)
      requireLinkageApplicable(libraries, runtime)
      val classpath = if testConfig then fullClasspath.value else (Runtime / fullClasspath).value
      val files = classpath.map(entry => fileConverter.value.toPath(entry.data).toFile.nn)
      val dependencyRequirements = Descriptor.fold(classpathDescriptors(files), runtime)
      requireInherited(libraries, dependencyRequirements)
      val requirements = (ownRequirements(libraries, flags) ++ dependencyRequirements).distinct
      val staging = new File(target.value, s"snx/vendored/${if testConfig then "test" else "main"}")
      val converter = fileConverter.value
      val cache = Def.cacheConfiguration.value
      val log = streams.value.log
      val projectBase = baseDirectory.value
      val rootBase = (LocalRootProject / baseDirectory).value
      val build =
        (name: String, spec: Vendored, linkage: Linkage) =>
          buildVendored(
            name,
            spec,
            linkage,
            mode,
            runtime,
            clang.toFile.nn,
            clangPP.toFile.nn,
            projectBase,
            rootBase,
            target.value,
            staging,
            cache,
            converter,
            log)
      val (rebound, reconciliation) = rebind(base, requirements, libraries.map(l => l.name -> l).toMap, runtime, build)
      // Routine for an all-system link (every requirement is a default `-l`), so log at info only when the project
      // provisions a library locally.
      val emit: String => Unit = if libraries.exists(_.provisioning != Provisioning.System) then log.info(_) else log.debug(_)
      reconciliation.foreach(emit)
      val propagated = enforceMultithreading(rebound, requirements.requiresMultithreading, SNX.multithreading.value)
      SNX.modifiers.value.foldLeft(Native(propagated))((native, modifier) => modifier.lift(runtime).fold(native)(_(native)))
    }
  )

  // The project's own requirements as a wire Usage: each library's name in its LinkMode channel, plus the Flags
  // residual.
  private[sbt] def ownRequirements(libraries: Seq[NativeLibrary], flags: Flags): Usage =
    val plain = libraries.collect { case l if l.mode == LinkMode.Plain => l.name }
    val frameworks = libraries.collect { case l if l.mode == LinkMode.Framework => l.name }
    val wholeArchive = libraries.collect { case l if l.mode == LinkMode.WholeArchive => l.name }
    Usage(plain, frameworks, wholeArchive, flags.defines, flags.linkFlags, flags.multithreaded)

  // The configurations a library folds into the main link (compile/runtime) and the test link (+test), under sbt's
  // config extension (Test extends Runtime extends Compile).
  private val mainConfigs = Set("compile", "runtime")
  private val testConfigs = Set("compile", "runtime", "test")

  private[sbt] def visible(library: NativeLibrary, configs: Set[String]): Boolean =
    library.configurations.forall(spec => spec.split(",").nn.iterator.flatMap(Option(_)).exists(name => configs.contains(name.trim.nn)))

  // Fail when a `noSystemDefault` library is left System-provisioned, catching it at configuration time.
  private[sbt] def requireProvisioned(libraries: Seq[NativeLibrary]): Unit =
    libraries.foreach: library =>
      if !library.systemDefault && library.provisioning == Provisioning.System then
        fail(
          SNXError.UnprovisionedLibrary(
            s"native library '${library.name}' has no system default; provision it (Vendored or Unmanaged) in SNX.libraries"))

  // Fail when a library declared `.inherited` names no requirement any resolved descriptor carries. The rebind is
  // name-keyed, so a mistyped name is otherwise indistinguishable from a legitimately different library: the inherited
  // requirement keeps its `-l<name>` default, the misnamed library links alongside it, and where the system supplies
  // the inherited name the link succeeds against the wrong library. Checked against the DEPENDENCY requirements alone
  // - the project's own libraries also fold into the link, and matching against those would make this vacuous.
  private[sbt] def requireInherited(libraries: Seq[NativeLibrary], dependencyRequirements: Usage): Unit =
    val required = (dependencyRequirements.libraries ++ dependencyRequirements.frameworks ++ dependencyRequirements.wholeArchive).toSet
    libraries
      .filter(_.inherited)
      .foreach: library =>
        if !required.contains(library.name) then
          val offered = if required.isEmpty then "no dependency requires a native library" else required.toSeq.sorted.mkString(", ")
          fail(
            SNXError.UnmatchedLibrary(
              s"native library '${library.name}' is declared inherited, but no resolved descriptor requires it ($offered); " +
                "correct the name, or drop `.inherited` if this library is the project's own"))

  // Fail when an `Unmanaged` library carries a linkage that resolves for `runtime`: its source is compiled into the
  // binary, so a link linkage is meaningless. A per-platform selector that does not match `runtime` is a no-op.
  private[sbt] def requireLinkageApplicable(libraries: Seq[NativeLibrary], runtime: NativeRuntime): Unit =
    libraries.foreach: library =>
      if library.provisioning == Provisioning.Unmanaged && library.linkage.isDefinedAt(runtime) then
        fail(
          SNXError.UnsupportedLinkage(
            s"native library '${library.name}' is Unmanaged - its source is compiled into the binary, so a link linkage does " +
              "not apply; remove the .linkage"))

  // Fold the resolved requirements onto `base`: each renders its default `-l<name>` at its link position, unless a
  // local provisioning claims the name - a Vendored realises its archive, includes, and closure; an Unmanaged
  // suppresses the default. The Flags residual follows. Returns the configuration and the reconciliation report.
  private[sbt] def rebind(
    base: NativeConfig,
    requirements: Usage,
    libraries: Map[String, NativeLibrary],
    runtime: NativeRuntime,
    build: (String, Vendored, Linkage) => (Artefacts, Boolean)): (NativeConfig, Seq[String]) =
    val report = Seq.newBuilder[String]
    def realise(config: NativeConfig, name: String, mode: LinkMode): NativeConfig =
      libraries.get(name) match
        case Some(library) =>
          val linkage = library.linkage.applyOrElse(runtime, (_: NativeRuntime) => provisioningDefault(library.provisioning))
          library.provisioning match
            case Provisioning.Vendored(spec) =>
              if linkage == Linkage.Dynamic then requireDynamicVendorable(runtime, mode, name)
              val (artefacts, built) = build(name, spec, linkage)
              report +=
                s"snx library '$name': vendored, ${if built then "built" else "cache hit"}, linked ${linkageLabel(linkage)} (${artefacts.libraries.size} file(s))"
              val withLibraries = config
                .withLinkingOptions(config.linkingOptions ++ vendoredLink(runtime, mode, linkage, name, artefacts.libraries))
                .withCompileOptions(config.compileOptions ++ artefacts.includes.map(dir => s"-I${dir.getAbsolutePath}"))
              applyFlags(withLibraries, spec.closureFor(runtime))
            case Provisioning.Unmanaged =>
              report += s"snx library '$name': unmanaged source (symbols compiled in)"
              config
            case Provisioning.System =>
              report += s"snx library '$name': system, linked ${linkageLabel(linkage)}"
              config.withLinkingOptions(config.linkingOptions ++ systemLink(runtime, mode, linkage, name))
        case None =>
          report += s"snx library '$name': default -l$name"
          config.withLinkingOptions(config.linkingOptions ++ systemLink(runtime, mode, Linkage.Dynamic, name))
    val withLibraries = Seq(
      requirements.libraries -> LinkMode.Plain,
      requirements.frameworks -> LinkMode.Framework,
      requirements.wholeArchive -> LinkMode.WholeArchive
    ).foldLeft(base) { case (config, (names, mode)) => names.foldLeft(config)((cfg, name) => realise(cfg, name, mode)) }
    (applyFlags(withLibraries, Flags(requirements.defines, requirements.linkFlags, false)), report.result())
  end rebind

  // The linkage a provisioning defaults to when a library declares none: System dynamic, Vendored static.
  private[sbt] def provisioningDefault(provisioning: Provisioning): Linkage = provisioning match
    case Provisioning.System      => Linkage.Dynamic
    case Provisioning.Vendored(_) => Linkage.Static
    case Provisioning.Unmanaged   => Linkage.Dynamic

  // The link tokens for a system library `name` in its link mode and linkage, rendered per platform. A dynamic library
  // is a plain `-l<name>`, framework flag, or name whole-archive; a static one forces that static.
  private[sbt] def systemLink(runtime: NativeRuntime, mode: LinkMode, linkage: Linkage, name: String): Seq[String] =
    val dynamic = dynamicSystemLink(runtime, mode, name)
    linkage match
      case Linkage.Dynamic => dynamic
      case Linkage.Static  =>
        mode match
          case LinkMode.Framework =>
            fail(SNXError.UnsupportedLinkage(s"native framework '$name' cannot be linked statically"))
          case LinkMode.Plain | LinkMode.WholeArchive => staticSystem(runtime, name, dynamic)

  // A system library's dynamic link tokens: `-l<name>`, the macOS framework flag, or the name whole-archive form.
  private def dynamicSystemLink(runtime: NativeRuntime, mode: LinkMode, name: String): Seq[String] =
    mode match
      case LinkMode.Plain        => Seq("-l" + name)
      case LinkMode.WholeArchive => Modifier.wholeArchiveName(runtime, name)
      case LinkMode.Framework    =>
        runtime match
          case NativeRuntime.Darwin(_)                                 => Seq("-framework", name)
          case NativeRuntime.Linux(_, _) | NativeRuntime.Windows(_, _) => Seq.empty

  // Force a system library's `dynamic` tokens static, per platform: GNU and MinGW bracket with `-Bstatic`/`-Bdynamic`.
  // MSVC has no `-Bstatic`, so `-l<name>` cannot force the static `.lib` over an import `.lib` - static selection there
  // is by lib name, making `.linkage(Static)` a no-op, so it fails fast pointing at the static name. macOS cannot force
  // a `-l` static either, so it fails fast pointing at a Vendored provisioning.
  private def staticSystem(runtime: NativeRuntime, name: String, dynamic: Seq[String]): Seq[String] =
    runtime match
      case NativeRuntime.Linux(_, _) | NativeRuntime.Windows(_, ABI.MinGw) =>
        Seq("-Wl,-Bstatic") ++ dynamic ++ Seq("-Wl,-Bdynamic")
      case NativeRuntime.Windows(_, ABI.Msvc) =>
        fail(
          SNXError.UnsupportedLinkage(
            s"system library '$name' cannot be forced static on MSVC, whose linker has no -Bstatic; static selection is by " +
              s"lib name, so name the static archive directly (for example NativeLibrary(\"${name}_static\")), or provision it Vendored"))
      case NativeRuntime.Darwin(_) =>
        fail(
          SNXError.UnsupportedLinkage(
            s"system library '$name' cannot be linked statically on macOS; provision it as Vendored to supply a static archive"))

  // The link tokens for a vendored library's built files, per linkage. A Static build links its archive(s) by path
  // (archiveLink); a Dynamic build links `-l<name>` against the built shared library and adds its directory to the link
  // and runtime search paths (`-L`, `-rpath`) - a system dynamic link plus the build's own search path, the target
  // supplying the shared library at runtime. The infeasible dynamic combinations are rejected before the build by
  // requireDynamicVendorable, so only the feasible ones are rendered here.
  private def vendoredLink(runtime: NativeRuntime, mode: LinkMode, linkage: Linkage, name: String, libraries: Seq[File]): Seq[String] =
    linkage match
      case Linkage.Static  => archiveLink(runtime, mode, libraries)
      case Linkage.Dynamic =>
        val dirs = libraries.map(_.getParentFile.nn.getAbsolutePath.nn).distinct
        dynamicSystemLink(runtime, mode, name) ++ dirs.flatMap(dir => Seq("-L" + dir) ++ runtimeSearch(runtime, dir))

  // Reject the infeasible dynamic-linkage requests for a vendored library before it is built: whole-archive is a
  // static-archive operation, and a dynamically-linked vendored library on Windows needs DLL redistribution (a
  // follow-on). The feasible cases - Plain/Framework on Linux or macOS - pass.
  private def requireDynamicVendorable(runtime: NativeRuntime, mode: LinkMode, name: String): Unit =
    mode match
      case LinkMode.WholeArchive =>
        fail(
          SNXError.UnsupportedLinkage(
            s"vendored native library '$name' is whole-archive, a static-archive operation, and cannot be linked dynamically"))
      case LinkMode.Plain | LinkMode.Framework => ()
    runtime match
      case NativeRuntime.Linux(_, _) | NativeRuntime.Darwin(_) => ()
      case NativeRuntime.Windows(_, _)                         =>
        fail(
          SNXError.UnsupportedLinkage(
            s"dynamically linking the vendored native library '$name' on Windows requires DLL redistribution, a follow-on; " +
              "link it statically, or declare it System to link a host-provided library"))

  // The runtime search-path tokens so a dynamically-linked vendored library is found when the binary runs on the build
  // host (its tests and local `run`): an `-rpath` entry pointing at the build directory. PROVEN on Linux; the macOS
  // `-rpath` is emitted but not yet CI-verified (no local mac host - CMake's default `@rpath` install names, CMP0042,
  // are expected to resolve it). Windows has no `-rpath`, so a dynamically-linked vendored DLL is rejected earlier
  // (requireDynamicVendorable).
  private def runtimeSearch(runtime: NativeRuntime, dir: String): Seq[String] = runtime match
    case NativeRuntime.Linux(_, _) | NativeRuntime.Darwin(_) => Seq("-Wl,-rpath," + dir)
    case NativeRuntime.Windows(_, _)                         => Seq.empty

  // The link tokens for a vendored library's built static archives, in its link-mode syntax. GNU ld and MinGW's ld
  // resolve an archive only against references made before it, so a set referring among itself fails in some order -
  // in every order once it holds a cycle - unless it is grouped. ld64 and link.exe search archives without regard to
  // order, which the vendored/cmakeproject fixture checks on their CI cells. Whole-archive loads every member, so
  // order cannot drop one.
  private[sbt] def archiveLink(runtime: NativeRuntime, mode: LinkMode, archives: Seq[File]): Seq[String] =
    mode match
      case LinkMode.WholeArchive => archives.flatMap(archive => Modifier.wholeArchivePath(runtime, archive.getAbsolutePath.nn))
      case LinkMode.Plain | LinkMode.Framework =>
        val paths = archives.map(_.getAbsolutePath.nn)
        runtime match
          case NativeRuntime.Linux(_, _) | NativeRuntime.Windows(_, ABI.MinGw) if paths.sizeIs > 1 =>
            Seq("-Wl,--start-group") ++ paths ++ Seq("-Wl,--end-group")
          case NativeRuntime.Linux(_, _) | NativeRuntime.Windows(_, _) | NativeRuntime.Darwin(_) => paths

  private def linkageLabel(linkage: Linkage): String = linkage match
    case Linkage.Static  => "static"
    case Linkage.Dynamic => "dynamic"

  // Append `flags`' link flags and `-D` defines onto `config`; multithreading is enforced separately
  // (enforceMultithreading).
  private def applyFlags(config: NativeConfig, flags: Flags): NativeConfig =
    Contribution.merge(config, Contribution.empty.linkOptions(flags.linkFlags*).define(flags.defines*))

  // Bind SNX.link to the tagged link task; uncached because the result is a File.
  private def linkSettings(testConfig: Boolean): Seq[Setting[?]] = Seq(
    SNX.link := Def.uncached(linkTask(testConfig).value)
  )

  // Link the Scala Native binary: assemble the toolchain Config over the resolved SNX.config and drive the Scala Native
  // build inside a fresh Scope. A test binary links `TestMain` as an application; a main binary links the deliverable.
  // Tagged to serialise concurrent links.
  private def linkTask(testConfig: Boolean): Def.Initialize[Task[File]] =
    Def
      .uncachedTask {
        val (buildTarget, mainClass) =
          if testConfig then (BuildTarget.application, Some(testMain))
          else resolveTarget(SNX.deliverable.value, selectMainClass.value)
        val converter = fileConverter.value
        val entries = if testConfig then fullClasspath.value else (Runtime / fullClasspath).value
        val classpath = entries.map(entry => converter.toPath(entry.data))
        val compilerConfig = SNX.config.value.config.withBuildTarget(buildTarget)
        val runtime = SNX.runtime.value
        val diagnostics = Seq.newBuilder[String]
        val config = Config.empty
          .withLogger(recordingLogger(streams.value.log, diagnostics))
          .withClassPath(classpath)
          .withBaseDir(crossTarget.value.toPath.nn)
          .withModuleName(moduleName.value)
          .withMainClass(mainClass)
          .withTestConfig(testConfig)
          .withCompilerConfig(compilerConfig)
        val outcome = scala.util.Try(Scope(implicit scope => Build.buildCachedAwait(config).toFile.nn))
        // Attribution reads the dependency descriptors again, so it runs only once the link has already failed.
        def attribute(failure: Throwable): File =
          unresolvedLibraries(diagnostics.result()) match
            case Nil   => throw failure // scalafix:ok DisableSyntax.throw
            case names =>
              val files = entries.map(entry => converter.toPath(entry.data).toFile.nn)
              val required = Descriptor.fold(classpathDescriptors(files), runtime)
              fail(SNXError.UnresolvedLibrary(unresolvedMessage(names, (required.libraries ++ required.wholeArchive).toSet)))
        outcome.fold(attribute, identity)
      }
      .tag(linkTag)

  // Override `run` to execute the linked binary with the configured environment, and reject `runMain` (a native binary
  // has a single entry point).
  private def runSettings: Seq[Setting[?]] = Seq(
    run := Def.inputTask {
      val arguments = Def.spaceDelimited("<arg>").parsed
      val binary = SNX.link.value
      val command = binary.getAbsolutePath.nn +: arguments
      val log = streams.value.log
      log.info(command.mkString("running ", " ", ""))
      val exitCode = Subprocess.run(command, Some(baseDirectory.value), (run / envVars).value.toSeq, Subprocess.Output.Console)
      if exitCode != 0 then fail(SNXError.RunFailed(s"Nonzero exit code from ${binary.getName}: $exitCode"))
    }.evaluated,
    runMain := Def.inputTask {
      val _ = Def.spaceDelimited("<arg>").parsed
      fail(SNXError.RunMainUnsupported("runMain is unsupported for Scala Native - a native binary has one entry point; use run."))
    }.evaluated
  )

  // Route the Test configuration's test frameworks through the linked native test binary. Overriding
  // `loadedTestFrameworks` (rather than `test`) keeps sbt's own selection and reporting; `definedTestNames` is
  // re-triggered off it so a plain `Test / compile` does not link the test binary.
  private def testSettings: Seq[Setting[?]] = Seq(
    loadedTestFrameworks := Def.uncached {
      if fork.value then fail(SNXError.TestForkUnsupported("Test / fork must be false for a Scala Native project."))
      val frameworks = testFrameworks.value
      val names = frameworks.map(_.implClassNames.toList).toList
      val config = TestAdapter
        .Config()
        .withBinaryFile(SNX.link.value)
        .withEnvVars((test / envVars).value)
        .withLogger(nativeLogger(streams.value.log))
      val adapter = register(new TestAdapter(config))
      frameworks.zip(adapter.loadFrameworks(names)).collect { case (framework, Some(loaded)) => (framework, loaded) }.toMap
    },
    definedTestNames := definedTests
      .map(_.map(_.name).distinct)
      .storeAs(definedTestNames)
      .triggeredBy(loadedTestFrameworks)
      .value,
    // The suite-replay key hashes only JVM-side inputs, so a relinked binary would replay stale test successes;
    // keying on the binary's digest corrects that. The `definedTestDigests` rebind drops upstream's
    // `.triggeredBy(compile)`, which would otherwise force a link on a plain `Test / compile`.
    definedTestDigests := IncrementalTest.definedTestDigestTask.value,
    extraTestDigests += Def.uncached(Digest.sha256Hash(SNX.link.value.toPath.nn))
  )

  private def fail(error: SNXError): Nothing =
    throw error // scalafix:ok DisableSyntax.throw

  // Register a test adapter for closure when the enclosing sbt task completes (see `onComplete`).
  private def register(adapter: TestAdapter): TestAdapter =
    val _ = adapters.updateAndGet(opened => adapter :: opened)
    adapter

  private def nativeLogger(log: sbt.util.Logger): NativeLogger =
    NativeLogger(
      (throwable: Throwable) => log.trace(throwable),
      (message: String) => log.debug(message),
      (message: String) => log.info(message),
      (message: String) => log.warn(message),
      (message: String) => log.error(message)
    )

  // As `nativeLogger`, but retaining what the toolchain reports. Scala Native raises a failed link as
  // `BuildException("Failed to link ...")` (Scala Native 0.5.13's `LLVM.scala`), which names the output rather than
  // the cause; the linker's own diagnosis reaches the logger instead. Retaining it is what lets a link failure be
  // attributed.
  //
  // The severity a diagnosis arrives at is NOT a reliable guide, so every level above debug is retained: Scala Native
  // routes the linker's stdout to info and its stderr to error, and which stream carries a fatal error is the
  // linker's choice. link.exe writes `LNK1104: cannot open file 'foo.lib'` to STDOUT, so it arrives as info, while
  // lld-link writes the same condition to stderr. Retaining only the error channel loses the former entirely.
  private[sbt] def recordingLogger(log: sbt.util.Logger, diagnostics: scala.collection.mutable.Builder[String, Seq[String]]): NativeLogger =
    def record(emit: String => Unit)(message: String): Unit =
      val _ = diagnostics += message
      emit(message)
    NativeLogger(
      (throwable: Throwable) => log.trace(throwable),
      (message: String) => log.debug(message),
      record(message => log.info(message)),
      record(message => log.warn(message)),
      record(message => log.error(message))
    )

  // Library names a linker reported as unresolvable. Every linker words this differently and the text is foreign
  // input, so the known forms are recognised rather than switched on the platform, and anything unrecognised leaves
  // the toolchain's own error untouched. Each form below was taken from real output, not from documentation: GNU ld
  // and gold `cannot find -lfoo`; lld under the GNU driver `unable to find library -lfoo`; ld64 `library not found
  // for -lfoo` and, from Xcode 15, `library 'foo' not found`. Windows needs one pattern for three spellings of the
  // same thing, because the linker differs by runner as well as by toolchain: link.exe reports `LNK1104: cannot open
  // file 'foo.lib'`, lld-link reports `could not open 'foo.lib'`, and LNK1181 reports `cannot open input file
  // 'foo.lib'` where an input is named on the command line.
  private val unresolvedForms = Seq(
    "cannot find -l([^\\s:,]+)".r,
    "unable to find library -l([^\\s:,]+)".r,
    "library not found for -l([^\\s:,]+)".r,
    "library '([^']+)' not found".r,
    "(?:cannot open(?: input)? file|could not open) '([^']+)\\.lib'".r
  )

  private[sbt] def unresolvedLibraries(diagnostics: Seq[String]): Seq[String] =
    diagnostics.flatMap(line => unresolvedForms.flatMap(form => form.findAllMatchIn(line).flatMap(m => Option(m.group(1))))).distinct

  // Turn an unresolved library into a directed failure. A name a dependency's descriptor requires is the confusing
  // case - the consumer never declared it and the linker names it without saying where it came from - so that
  // provenance leads. Everything else still gets the remedy, since the surrounding linker output rarely says how a
  // Scala Native build supplies a C library.
  private[sbt] def unresolvedMessage(names: Seq[String], required: Set[String]): String =
    def describe(name: String): String =
      val origin = if required.contains(name) then ", required by a resolved dependency's descriptor" else ""
      s"'$name'$origin"
    val subject = if names.sizeIs == 1 then "native library" else "native libraries"
    s"the link could not resolve $subject ${names.map(describe).mkString(", ")}. Provide each with " +
      "SNX.libraries - `NativeLibrary(\"name\")` for a system library, `NativeLibrary(\"name\", Vendored...)` to " +
      "build it from source, or `NativeLibrary(\"name\", Provisioning.Unmanaged)` to compile your own sources in"

  // The build target follows the deliverable ALONE: a Library.Static archives, a Library.Shared links a shared object,
  // an Executable links an application. The static C runtime is a separate opt-in (SNX.staticRuntime) rather than a
  // deliverable kind, and the test binary is always an application, so neither reaches here. NIR is published as a jar
  // rather than linked, and an Executable cannot be linked without a main class, so both fail fast.
  private[sbt] def resolveTarget(deliverable: Deliverable, main: Option[String]): (BuildTarget, Option[String]) =
    deliverable match
      case Deliverable.NIR =>
        fail(SNXError.NotLinkable("the NIR deliverable is published as a jar, not linked"))
      case Deliverable.Library.Static => (BuildTarget.libraryStatic, None)
      case Deliverable.Library.Shared => (BuildTarget.libraryDynamic, None)
      case Deliverable.Executable     =>
        if main.isEmpty then fail(SNXError.MissingMainClass("an Executable deliverable requires a main class"))
        else (BuildTarget.application, main)

  // A classified dependency resolves under the target's OS/arch classifier; an unclassified one resolves as declared.
  private[sbt] def derive(target: TargetPlatform, dependency: NativeDependency): ModuleID =
    if dependency.classified then dependency.module.classifier(target.classifier) else dependency.module

  // The project's own exported requirements per runtime: its main-visible `SNX.libraries` names and modes plus the
  // `SNX.flags` residual. Test-only and Unmanaged libraries are excluded.
  private def exportedRequirements(
    libraries: PartialFunction[NativeRuntime, Seq[NativeLibrary]],
    flags: PartialFunction[NativeRuntime, Flags]): PartialFunction[NativeRuntime, Usage] = { case runtime =>
    val exported = libraries
      .applyOrElse(runtime, (_: NativeRuntime) => Seq.empty[NativeLibrary])
      .filter(library => library.provisioning != Provisioning.Unmanaged && visible(library, mainConfigs))
    ownRequirements(exported, flags.applyOrElse(runtime, (_: NativeRuntime) => Flags.empty))
  }

  // Write the NIR deliverable's descriptor as a managed resource, byte-stably and only when its content changes. A
  // non-NIR deliverable or an empty requirement set writes nothing.
  private def descriptorResource: Def.Initialize[Task[Seq[File]]] = Def.uncachedTask {
    if SNX.deliverable.value != Deliverable.NIR then Seq.empty
    else
      val module = Module(organization.value, moduleName.value, version.value)
      val requirements = exportedRequirements(SNX.libraries.value, SNX.flags.value)
      val descriptor = Descriptor.build(module, SNX.classified.value, SNX.target.value, requirements)
      if descriptor.usage.isEmpty then Seq.empty
      else
        val resource = new File((Compile / resourceManaged).value, Descriptor.resourcePath)
        writeIfChanged(resource, Descriptor.render(descriptor))
        Seq(resource)
  }

  // Write `content` to `file` only when it differs from the current content (byte-stability), creating parent
  // directories.
  private def writeIfChanged(file: File, content: String): Unit =
    val current = if file.isFile then Some(IO.read(file)) else None
    if !current.contains(content) then IO.write(file, content)

  // Classified publishing for a per-platform NIR library (SNX.classified): the native content publishes under the
  // build's OS/arch classifier, the unclassified main coordinate carries a manifest-only placeholder jar. Disabled by
  // default.
  private def classifiedPublish: Seq[Setting[?]] = Seq(
    artifacts := {
      val base = artifacts.value
      if SNX.classified.value then base :+ (Compile / packageBin / artifact).value.withClassifier(Some(SNX.target.value.classifier))
      else base
    },
    packagedArtifacts := Def.uncached {
      val base = packagedArtifacts.value
      if !SNX.classified.value then base
      else
        val mainArtifact = (Compile / packageBin / artifact).value
        // Both derive from the same main artefact so the (classifier, type, extension) keys match; otherwise the
        // classified entry is orphaned and silently not published.
        val classified = mainArtifact.withClassifier(Some(SNX.target.value.classifier))
        val content = (Compile / packageBin).value
        val placeholderRef: HashedVirtualFileRef =
          fileConverter.value.toVirtualFile(placeholder(new File(target.value, s"snx/${moduleName.value}.jar"), moduleName.value).toPath.nn)
        base.updated(mainArtifact, placeholderRef).updated(classified, content)
    }
  )

  // 1980-01-01T00:00:00Z (the earliest zip timestamp); fixed so the placeholder is byte-identical across rebuilds.
  final private val placeholderEpochMillis: Long = 315532800000L

  // A manifest-only placeholder jar for the unclassified main artefact (the content publishes under classifiers).
  private def placeholder(out: File, name: String): File =
    val manifest = new Manifest()
    val attributes = manifest.getMainAttributes.nn
    attributes.putValue("Manifest-Version", "1.0")
    attributes.putValue("Snx-Placeholder", s"$name: platform artefacts publish under OS/arch classifiers.")
    IO.jar(Seq.empty[(File, String)], out, manifest, Some(placeholderEpochMillis))
    out

  // The descriptors carried by the entries of a consumer's classpath, in classpath (dependency) order.
  private[sbt] def classpathDescriptors(files: Seq[File]): Seq[Descriptor] =
    files.flatMap(file => descriptorText(file).map(Descriptor.parse))

  // The descriptor text a classpath entry carries at Descriptor.resourcePath - a directory file or a jar entry.
  private def descriptorText(file: File): Option[String] =
    if file.isDirectory then
      val resource = new File(file, Descriptor.resourcePath)
      if resource.isFile then Some(IO.read(resource)) else None
    else if file.isFile && file.getName.nn.endsWith(".jar") then
      Using.resource(new ZipFile(file)): archive =>
        Option(archive.getEntry(Descriptor.resourcePath)).map: entry =>
          Using.resource(archive.getInputStream(entry).nn)(stream => new String(stream.readAllBytes().nn, "UTF-8"))
    else None

  // Enforce a propagated multithreading requirement: force multithreading on, or fail if the project disabled it.
  private[sbt] def enforceMultithreading(config: NativeConfig, required: Boolean, setting: Option[Boolean]): NativeConfig =
    if !required then config
    else
      setting match
        case Some(false) =>
          fail(SNXError.MultithreadingRequired("a native dependency requires multithreading, which this project has disabled"))
        case _ => config.withMultithreading(Some(true))

  // Build a vendored library for `runtime`, returning its artefacts and whether they were built this run rather than
  // served from the cache. The origins differ in how the source is identified to that cache: a Local directory is
  // content-hashed, while a resolved commit is already an immutable identity, so a Git origin keys on it and never
  // walks the fetched tree.
  private def buildVendored(
    named: String,
    library: Vendored,
    linkage: Linkage,
    mode: Mode,
    runtime: NativeRuntime,
    clang: File,
    clangPP: File,
    projectBase: File,
    rootBase: File,
    projectTarget: File,
    staging: File,
    cache: BuildWideCacheConfiguration,
    converter: FileConverter,
    log: Logger): (Artefacts, Boolean) =
    // The backend's view of this library's build, staged under `staging` as `name`.
    def vendoring(name: String) =
      Backend.Vendoring(named, Seq(rootBase, projectBase).distinct, targets(rootBase, projectBase, projectTarget), new File(staging, name))
    // Refused from the path alone, so a project directory outside the source fails before any fetch or digest.
    library.backend match
      case cmake: Backend.CMake =>
        try
          val _ = Backend.projectDirectory(cmake.directory)
        catch case error: SNXError => fail(SNXError.forLibrary(named, error))
      case Backend.Command(_) => ()
    // Every typed failure of the build names its library: a fetch, a staging cleared, the backend.
    try
      library.origin match
        case Origin.Local(directory) =>
          val location = resolveDir(directory, projectBase, rootBase)
          val name = slug(directory)
          cachedBuild(
            name,
            library.backend,
            runtime,
            linkage,
            mode,
            clang,
            clangPP,
            Vendored.contentDigest(location),
            location,
            location,
            () => (),
            vendoring(name),
            staging,
            cache,
            converter,
            log
          )
        case Origin.Git(uri, ref) =>
          val clones = new File(staging, "clones")
          val commit = resolveGitCommit(uri, ref, staging, log)
          val name = s"git-${Hash.trimHashString(s"$uri@$commit", 8)}"
          def fetched(): Unit =
            val _ = fetch(uri, commit, clones, log)
          cachedBuild(
            name,
            library.backend,
            runtime,
            linkage,
            mode,
            clang,
            clangPP,
            s"git:$uri@$commit",
            worktree(uri, commit, clones),
            // Outside the clone: a recipe that reads it can create it (sbt's IO.read makes a file's parent), and only the
            // clone's completion marker may tell `fetch` the source is already fetched.
            new File(staging, s"$name.unfetched"),
            () => fetched(),
            vendoring(name),
            staging,
            cache,
            converter,
            log
          )
      end match
    catch case error: SNXError => fail(SNXError.forLibrary(named, error))
    end try
  end buildVendored

  // Build `backend` for `runtime`, cached per library: `locate` makes the source present at `location`, on a miss
  // only, and the key combines `sourceId`, toolchainId, and `backend.cacheKey`. Returns the artefacts and whether they
  // were built this run (false = served from the cache). CacheLevelTag.Local - a compiled archive is not portable.
  private def cachedBuild(
    name: String,
    backend: Backend,
    runtime: NativeRuntime,
    linkage: Linkage,
    mode: Mode,
    clang: File,
    clangPP: File,
    sourceId: String,
    location: File,
    unread: File,
    locate: () => Unit,
    vendoring: Backend.Vendoring,
    staging: File,
    cache: BuildWideCacheConfiguration,
    converter: FileConverter,
    log: Logger): (Artefacts, Boolean) =
    val outputDir = cache.outputDirectory
    // Keyed against a source (`unread`: for a Git origin a path no fetch creates) and a staging directory that do not
    // exist, so a recipe reading either keys the same whether or not an earlier build left them on disk, and the check
    // after the fetch refuses it on every attempt rather than only the first. A Local source is present and keyed by
    // its content, so it is keyed where it is.
    val keying = BuildContext(unread, new File(staging, s"$name.unread"), runtime, linkage, mode, clang, clangPP, Argument.jobs)
    val backendKey = backend.cacheKey(keying, vendoring)
    val key =
      List(BuildInfo.version, runtime.toString, linkage.toString, mode.name, toolchainId(clang, clangPP), sourceId) ++
        backendKey
    val sourceStaging = keyedStaging(staging, name, key)
    val context = keying.copy(source = location, staging = sourceStaging)
    val locks = buildLocks.updateAndGet(current => if current.contains(key) then current else current.updated(key, new Object))
    val lock = locks(key)
    // The action-cache block runs only on a miss, so it flips this to record that the archive was built this run
    // (rather than served from the cache) for the reconciliation report.
    val built = new java.util.concurrent.atomic.AtomicBoolean(false)
    val (archives, includes) = lock.synchronized {
      ActionCache.cache[Seq[String], (Seq[String], Seq[String])](
        key,
        Digest.zero,
        Digest.zero,
        List(CacheLevelTag.Local),
        cache
      ) { _ =>
        built.set(true)
        locate()
        remove(sourceStaging)
        // The key was computed before the source was fetched and the staging cleared; a backend key that differs now
        // read one of them, so the key does not describe this build and caching under it would serve the wrong archive.
        if backend.cacheKey(context, vendoring) != backendKey then
          fail(
            SNXError.RecipeChanged(
              s"snx: vendored library '${vendoring.library}': its recipe differs between when it was keyed and when it ran: " +
                "a recipe is keyed before its source is fetched and its staging prepared, so it names the files it uses - " +
                "a Matching for a set of them - rather than listing or reading the source"))
        val artefacts = backend.build(context, vendoring, log)
        requireStaged(artefacts.libraries ++ artefacts.includes, sourceStaging, vendoring.library)
        val outputs =
          artefacts.libraries.map(file => converter.toVirtualFile(file.toPath.nn)) ++
            artefacts.includes.map(dir => ActionCache.packageDirectory(converter.toVirtualFile(dir.toPath.nn), converter, outputDir))
        def relative(files: Seq[File]): Seq[String] = files.map(file => outputDir.relativize(file.toPath).toString)
        ActionCache.InternalActionResult((relative(artefacts.libraries), relative(artefacts.includes)), outputs)
      }
    }
    def absolute(paths: Seq[String]): Seq[File] = paths.map(path => outputDir.resolve(path).nn.toFile.nn)
    (Artefacts(absolute(archives), absolute(includes)), built.get())
  end cachedBuild

  // A build's staging, named by its key, so a changed build is a changed archive path: Scala Native's incremental link
  // keys on its configuration and the classpath, not on an archive's content, and would keep linking the earlier
  // archive. The key also tells apart origins whose names slug alike. Each part is framed by its length, so no two keys
  // render alike.
  private[sbt] def keyedStaging(staging: File, name: String, key: Seq[String]): File =
    new File(staging, s"$name-${Hash.trimHashString(key.map(part => s"${part.length}:$part").mkString, 16)}")

  // Verify every vendored output lies under `staging` so the action cache can capture it; fail clearly otherwise.
  private[sbt] def requireStaged(outputs: Seq[File], staging: File, library: String): Unit =
    val root = staging.toPath.nn.toAbsolutePath.nn.normalize.nn
    outputs.foreach: output =>
      if !output.toPath.nn.toAbsolutePath.nn.normalize.nn.startsWith(root) then
        fail(
          SNXError.OutputOutsideStaging(
            s"snx: vendored library '$library': '${output.getAbsolutePath}' lies outside the build staging directory " +
              s"'${staging.getAbsolutePath}'; a build writes its outputs, and a recipe its steps' directories and copies, " +
              "under the BuildContext staging directory"))

  // sbt's target directories, left out of a walk of a directory above them (a recipe naming the project directory),
  // so the outputs sbt rewrites on every build do not change the key; a path named inside them is keyed by content.
  // The project's own `target` is one of them wherever it is set, so the vendored staging always lies in one.
  private[sbt] def targets(rootBase: File, projectBase: File, projectTarget: File): Seq[File] =
    (Seq(new File(rootBase, "target"), new File(projectBase, "target"), projectTarget) ++ metaBuildTargets(rootBase)).distinct

  // Each meta-build's target under `build`: sbt compiles a loaded build's .sbt files into its `project/target`, and
  // loads `project` as a further build while it holds anything but its `target`, so a reload rewrites
  // `project/target`, `project/project/target`, and on down.
  private def metaBuildTargets(build: File): List[File] =
    val meta = new File(build, "project")
    val loaded = Option(meta.listFiles).exists(_.exists(_.nn.getName != "target"))
    new File(meta, "target") :: (if loaded then metaBuildTargets(meta) else Nil)

  // Resolve a Local vendored directory: relative to the project base if it exists there, else to the build root.
  private def resolveDir(directory: String, projectBase: File, rootBase: File): File =
    val inProject = new File(projectBase, directory)
    if inProject.isDirectory then inProject else new File(rootBase, directory)

  // The worktree `fetch` stages `uri` at `commit` into, known before the fetch runs.
  private def worktree(uri: String, commit: String, clones: File): File =
    new File(new File(clones, Hash.trimHashString(s"$uri@$commit", 8)), "source")

  // Stage the worktree of `uri` at `commit` under `clones`, reusing a completed staging (`materialise`). Only the
  // pinned commit is fetched (`--depth 1` - the referenced tree, not the whole history), falling back to a full clone
  // when a remote rejects fetching a bare commit. The repository is kept in a sibling directory of the worktree rather
  // than inside it, so a backend is handed checked-out sources alone: git's automatic maintenance detaches and goes on
  // rewriting the object store after `git fetch` has returned, and a backend walking a worktree with a repository
  // inside it then reads files that were enumerated and deleted before it reached them.
  private def fetch(uri: String, commit: String, clones: File, log: Logger): File =
    val worktree = SNXPlugin.worktree(uri, commit, clones)
    val staging = worktree.getParentFile.nn
    val repository = new File(staging, "git")
    def checkout(ref: String): Unit =
      IO.createDirectory(worktree)
      git(
        Some(worktree),
        "--git-dir",
        repository.getAbsolutePath,
        "--work-tree",
        worktree.getAbsolutePath,
        "checkout",
        "-q",
        ref,
        "--",
        ".")
    val _ = materialise(staging) {
      val shallow = scala.util.Try {
        git(None, "init", "--bare", "-q", repository.getAbsolutePath)
        git(None, "--git-dir", repository.getAbsolutePath, "remote", "add", "origin", uri)
        git(None, "--git-dir", repository.getAbsolutePath, "fetch", "-q", "--depth", "1", "origin", commit)
        checkout("FETCH_HEAD")
      }
      shallow.recover { case scala.util.control.NonFatal(_) =>
        log.debug(s"snx vendored git: shallow fetch of '$commit' from '$uri' failed; falling back to a full clone")
        remove(repository)
        remove(worktree)
        git(None, "clone", "--bare", "-q", uri, repository.getAbsolutePath)
        checkout(commit)
      }.get
    }
    worktree
  end fetch

  // Run git with automatic maintenance off. A vendored repository is fetched once and read once, so the background
  // repack `git fetch` would otherwise start serves nothing and outlives the call that triggered it.
  private def git(cwd: Option[File], arguments: String*): Unit =
    val command = Seq("git", "-c", "gc.auto=0", "-c", "maintenance.auto=false") ++ arguments
    if Subprocess.run(command, cwd, Seq.empty, Subprocess.Output.Console) != 0 then
      fail(SNXError.FetchFailed(s"snx: ${command.mkString(" ")} failed"))

  // Create `directory` with `build` unless a completed one is there. Completion is the marker written after `build`
  // returns, never the directory's existence: a fetch that failed or was interrupted, or a delete that could not
  // finish, leaves a directory without it - sbt's `IO.delete`, which `clean` uses, gives up silently on the read-only
  // object files git writes on Windows - and that directory is removed and built again rather than taken as fetched.
  private[sbt] def materialise(directory: File)(build: => Unit): File =
    val marker = new File(directory, completionMarker)
    if !marker.isFile then
      if directory.exists then remove(directory)
      val attempt = scala.util.Try(build)
      attempt match
        case scala.util.Success(_)     => IO.touch(marker)
        case scala.util.Failure(cause) =>
          // The marker is absent either way, so a removal that fails here is retried by the next build.
          val _ = scala.util.Try(remove(directory))
          throw cause // scalafix:ok DisableSyntax.throw
    directory

  private[sbt] val completionMarker = ".snx-complete"

  // Delete `file` and everything under it. Attributes are read without following links, and only a plain file or
  // directory is made writable or descended into: a symbolic link, a Windows junction or any other reparse point
  // (`isOther`) is deleted itself, so nothing it points to is changed or deleted. Making an entry writable lets Windows
  // delete git's read-only objects; it does not change a Windows directory, whose deletion needs no write access to
  // the directory itself. An entry that cannot be read or deleted fails the build by name.
  private[sbt] def remove(file: File): Unit =
    val path = file.toPath.nn
    def unremovable(cause: java.io.IOException): Nothing =
      fail(
        SNXError.DeleteFailed(s"snx: could not delete '${file.getAbsolutePath}' ($cause) while replacing a vendored directory; delete it " +
          "and build again"))
    val attributes =
      try
        Some(
          java.nio.file.Files
            .readAttributes(path, classOf[java.nio.file.attribute.BasicFileAttributes], java.nio.file.LinkOption.NOFOLLOW_LINKS)
            .nn)
      catch
        case _: java.nio.file.NoSuchFileException => None
        case cause: java.io.IOException           => unremovable(cause)
    attributes.foreach: found =>
      val plain = !found.isSymbolicLink && !found.isOther
      if plain then
        val _ = file.setWritable(true)
      if plain && found.isDirectory then Option(file.listFiles).toSeq.flatten.foreach(remove)
      try
        val _ = java.nio.file.Files.deleteIfExists(path)
      catch case cause: java.io.IOException => unremovable(cause)

  // Resolve a Git `ref` to the commit it names, so the vendored cache keys on the actual commit rather than a
  // possibly-moving `ref`: a moved branch or force-moved tag then invalidates the archive, and two hosts resolving the
  // same ref agree (cross-machine reproducible). A full commit SHA is immutable and used directly (no network). A tag
  // or branch is resolved via `git ls-remote`, and the commit is remembered under `staging` until `clean`, so a build
  // that cannot reach the remote takes that commit, which the cache already holds where it was built.
  private def resolveGitCommit(uri: String, ref: String, staging: File, log: Logger): String =
    if isFullSha(ref) then ref
    else
      val remembered = new File(new File(staging, "refs"), Hash.trimHashString(s"${uri.length}:$uri${ref.length}:$ref", 16))
      // A file that does not hold a full SHA, such as one cut short by an interrupted write, remembers nothing.
      def recalled: Option[String] = Option.when(remembered.isFile)(IO.read(remembered).trim.nn).filter(isFullSha)
      lsRemote(uri, ref) match
        case LsRemote.Resolved(commit) =>
          if !recalled.contains(commit) then IO.write(remembered, commit)
          commit
        case LsRemote.Missing     => fail(SNXError.FetchFailed(s"snx: '$uri' has no ref '$ref'"))
        case LsRemote.Unreachable =>
          recalled match
            case Some(commit) =>
              log.info(s"snx vendored git: could not reach '$uri'; building '$ref' at $commit, the commit it last resolved to")
              commit
            case None =>
              fail(
                SNXError.FetchFailed(
                  s"snx: could not reach '$uri' to resolve '$ref' to a commit, and no build here has resolved it since the " +
                    "last clean; build once with the remote reachable, or pin a full commit SHA, which builds without the network"))

  // Whether `ref` is a full (SHA-1 or SHA-256) commit hash - an immutable identity needing no remote resolution.
  private[sbt] def isFullSha(ref: String): Boolean =
    (ref.length == 40 || ref.length == 64) && ref.forall(char => (char >= '0' && char <= '9') || (char >= 'a' && char <= 'f'))

  // What `git ls-remote` says of a ref. Unreachable is git not running or exiting non-zero; a remote it reached exits
  // zero whether or not it has the ref.
  private enum LsRemote derives CanEqual:
    case Resolved(commit: String)
    case Missing, Unreachable

  // The commit a `ref` names on `uri` via `git ls-remote`, preferring an annotated tag's peeled commit (`<ref>^{}`).
  private def lsRemote(uri: String, ref: String): LsRemote =
    scala.util
      .Try(scala.sys.process.Process(Seq("git", "ls-remote", uri, ref)).!!)
      .fold(
        _ => LsRemote.Unreachable,
        output =>
          val lines = output.linesIterator.map(_.trim.nn).filter(_.nonEmpty).toSeq
          lines
            .find(_.endsWith("^{}"))
            .orElse(lines.headOption)
            .flatMap(_.split("\\s").nn.headOption)
            .filter(_.nonEmpty)
            .fold(LsRemote.Missing)(LsRemote.Resolved(_))
      )

  // A filesystem-safe staging label for a vendored origin.
  private def slug(value: String): String = value.replaceAll("[^A-Za-z0-9]+", "-").nn

  // A toolchain identity for the vendored cache key: the resolved C/C++ compilers actually used - their paths and the C
  // compiler's `--version`, so an `SNX.clang`/`SNX.clangPP` override or an in-place upgrade invalidates - the `cmake`
  // version, and the standard `CFLAGS`/`CXXFLAGS`/`CPPFLAGS` CMake folds into its compile flags. The resolved target
  // arch is already keyed via the NativeRuntime, and the CMake build pins its compiler (Backend.compilerPin) so ambient
  // `CC`/`CXX` do not affect it; a non-standard variable a project's own `CMakeLists` reads is not captured.
  private def toolchainId(clang: File, clangPP: File): String =
    def version(tool: String): String =
      scala.util
        .Try(scala.sys.process.Process(Seq(tool, "--version")).!!.linesIterator.find(_.nonEmpty).getOrElse(""))
        .toOption
        .getOrElse("")
    val env = Seq("CFLAGS", "CXXFLAGS", "CPPFLAGS").map(name => s"$name=${sys.env.getOrElse(name, "")}").mkString(";")
    s"clang=${clang.getAbsolutePath}@${version(clang.getAbsolutePath.nn)};clang++=${clangPP.getAbsolutePath};cmake=${version("cmake")};$env"

  // The toolchain base: the resolved clang/clang++, the discovered compile/link options (host paths cross-stripped),
  // and the user's include/lib directories.
  private def discovered(
    clang: Path,
    clangPP: Path,
    includeDirs: Seq[File],
    libDirs: Seq[File],
    cross: Boolean,
    runtime: NativeRuntime): NativeConfig =
    val compileOptions = compileSearchOptions(Discover.compileOptions(), includeDirs, cross)
    val linkingOptions =
      crossStrip(Discover.linkingOptions(), "-L", cross) ++ libDirs.map(dir => "-L" + dir.getAbsolutePath) ++
        stackMarking(runtime)
    NativeConfig.empty
      .withClang(clang)
      .withClangPP(clangPP)
      .withCompileOptions(compileOptions)
      .withLinkingOptions(linkingOptions)

  // Scala Native's `SafepointPollTrampoline-{x86_64,aarch64}.S` carry no `.note.GNU-stack`, so GNU ld infers an
  // executable stack for the entire link: the binaries ship `GNU_STACK RWE`, a hardened loader then refuses the
  // shared-library deliverable outright, and `ldd` reports "not a dynamic executable" for any of them. Scala Native
  // needs no executable stack - it says so itself in `delimcc/setjmp.S` - so this supplies the omitted fact rather
  // than masking the warning, and stays correct once those sections ship. Mach-O and PE have no equivalent marking.
  private[sbt] def stackMarking(runtime: NativeRuntime): Seq[String] = runtime match
    case NativeRuntime.Linux(_, _)   => Seq("-Wl,-z,noexecstack")
    case NativeRuntime.Darwin(_)     => Seq.empty
    case NativeRuntime.Windows(_, _) => Seq.empty

  // Order the compile search paths so the project's own headers out-rank ambient system ones. SNX.includeDirs are
  // emitted as `-I` (searched first); the toolchain-discovered package-manager/LLVM prefixes (/usr/local,
  // /opt/homebrew, ...) are DEMOTED to `-idirafter` (searched after every `-I` and the standard system dirs) on a host
  // build, so a vendored library's `-I` - appended later at the rebind - also out-ranks them and its headers are not
  // shadowed by a same-named system sibling (a Homebrew OpenSSL header shadowing a vendored aws-lc openssl header).
  // When cross-targeting the host include prefixes do not apply and are dropped entirely (as crossStrip does for `-L`).
  // Non-`-I` discovered options (`-Qunused-arguments`) are preserved.
  private[sbt] def compileSearchOptions(discovered: Seq[String], includeDirs: Seq[File], cross: Boolean): Seq[String] =
    val (includes, residual) = discovered.partition(_.startsWith("-I"))
    val user = includeDirs.map(dir => "-I" + dir.getAbsolutePath)
    val demoted = if cross then Seq.empty else includes.flatMap(option => Seq("-idirafter", option.stripPrefix("-I")))
    user ++ residual ++ demoted

  // Drop options beginning with `prefix` (a host `-I`/`-L` search path) when cross-targeting.
  private[sbt] def crossStrip(options: Seq[String], prefix: String, cross: Boolean): Seq[String] =
    if cross then options.filterNot(_.startsWith(prefix)) else options

  private def resolveClang(setting: Option[File]): Path =
    setting.map(_.toPath.nn).orElse(visualStudioClang(sys.env, SNX.host, "clang.exe")).getOrElse(Discover.clang())

  private def resolveClangPP(setting: Option[File]): Path =
    setting.map(_.toPath.nn).orElse(visualStudioClang(sys.env, SNX.host, "clang++.exe")).getOrElse(Discover.clangpp())

  // In a Visual Studio developer environment (VCINSTALLDIR, which vcvarsall sets), the Clang that Visual Studio ships:
  // its STL accepts only a Clang at least as new as its own, which a standalone LLVM found on PATH can lag. LLVM_BIN, the
  // explicit choice Scala Native's discovery honours, still wins.
  private[sbt] def visualStudioClang(env: Map[String, String], host: TargetPlatform, binary: String): Option[Path] =
    host.os match
      case OS.Windows if !env.contains("LLVM_BIN") =>
        val hostDirectory = host.arch match
          case Arch.X86_64  => "x64"
          case Arch.Aarch64 => "ARM64"
        env
          .get("VCINSTALLDIR")
          .map(directory => Path.of(directory, "Tools", "Llvm", hostDirectory, "bin", binary).nn)
          .filter(java.nio.file.Files.isRegularFile(_))
      case OS.Windows | OS.Linux | OS.Darwin => None

  // The ABI is never inferred from absence: where neither the triple nor the compiler names one, that is an error
  // rather than an assumed glibc, since absence cannot distinguish a supported libc from one that is not.
  // Fail when the build target's operating system contradicts the one the toolchain targets. Resolution takes the
  // operating system from `SNX.target` and the ABI from the triple, so a disagreement is caught by neither on its own -
  // and `gnu` is a valid environment for BOTH Linux (glibc) and Windows (MinGW), so a contradiction resolves to a
  // plausible wrong answer rather than to nothing: a Linux target reading a MinGW toolchain's triple yields glibc, and
  // every platform-keyed decision downstream - the descriptor pattern, the per-platform link rendering, static-linking
  // support, the published classifier - is then made for the wrong platform. Silent on a triple naming no operating
  // system this project knows, since there is then nothing to contradict.
  private[sbt] def requireAgreement(target: TargetPlatform, triple: String, clang: Path): Unit =
    NativeRuntime
      .os(triple)
      .filter(_ != target.os)
      .foreach: named =>
        fail(
          SNXError.TargetMismatch(s"SNX.target builds for ${target.os}, but '$clang' targets $named ('$triple'). Set SNX.target to the " +
            "platform the toolchain builds for, or SNX.clang to a toolchain for the target platform."))

  private[sbt] def resolveRuntime(target: TargetPlatform, triple: String, clang: Path): NativeRuntime =
    requireAgreement(target, triple, clang)
    NativeRuntime
      .parse(target, triple)
      .getOrElse:
        target.os match
          case OS.Linux =>
            probeLinuxLibc(clang, triple)
              .map(NativeRuntime.Linux(target.arch, _))
              .getOrElse(
                fail(
                  SNXError.UnsupportedTarget(
                    s"Unable to determine the Linux C library for target triple '$triple': it carries no environment " +
                      s"component, and '$clang' defines no __GLIBC__ when preprocessing <features.h> for that target. Set " +
                      "SNX.clang to a toolchain whose target triple names its environment, such as 'x86_64-linux-gnu' or " +
                      "'x86_64-linux-musl'.")))
          case OS.Windows =>
            fail(
              SNXError.UnsupportedTarget(
                s"Unable to determine the Windows ABI from target triple '$triple': it names neither 'msvc' nor 'gnu'. " +
                  "Set SNX.clang to a toolchain whose target triple names its environment."))
          // macOS carries no ABI axis, so `parse` always resolves it and this case cannot be reached.
          case OS.Darwin =>
            fail(SNXError.UnsupportedTarget(s"Unable to resolve a macOS native runtime from target triple '$triple'"))
  end resolveRuntime

  // Some toolchains report a triple carrying no environment component - openSUSE's clang reports `x86_64-suse-linux`,
  // and its `-print-effective-triple` agrees - leaving the C library unnameable from the triple alone. Putting the
  // question to the compiler, for the target it will compile against, honours that target, the sysroot and an
  // `SNX.clang` override, so the answer is the library the compile will actually see rather than the host's. Only a
  // positive `__GLIBC__` concludes: musl defines no identifying macro of its own, so absence is not evidence of musl.
  private[sbt] def probeLinuxLibc(clang: Path, triple: String): Option[ABI[OS.Linux]] =
    val command = Seq(clang.toString, "-target", triple, "-E", "-dM", "-x", "c", "-")
    val macros = StringBuilder()
    def record(line: String): Unit =
      val _ = macros.append(line).append('\n')
    val source = ByteArrayInputStream("#include <features.h>\n".getBytes(StandardCharsets.UTF_8))
    val exit = scala.util.Try(Process(command).#<(source).!(ProcessLogger(record, _ => ()))).getOrElse(1)
    Option.when(exit == 0 && macros.toString.contains("__GLIBC__"))(ABI.Glibc)

end SNXPlugin
