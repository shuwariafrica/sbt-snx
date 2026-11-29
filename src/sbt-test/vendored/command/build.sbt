enablePlugins(SNXPlugin)

scalaVersion := sys.props("scala.version")

SNX.deliverable := Executable

// libbase is named before libanswer, whose snx_answer calls into it, so the link resolves only where the plugin
// groups the archives on GNU ld (Linux, MinGW). The archiver, and on Windows the copied headers.cmd, are named bare, so
// each resolves through the PATH (and PATHEXT) the step sets.
SNX.libraries += {
  val headersCmd = baseDirectory.value / "tools" / "headers.cmd"
  NativeLibrary(
    "answer",
    Vendored.local("vendor/answer").command { ctx =>
      val include = ctx.staging / "include"
      val archiver = Toolchain.archiver(ctx)
      val name = archiver.getName.stripSuffix(".exe")
      val path = (ctx.clang.getParentFile.getAbsolutePath +: Toolchain.path).mkString(java.io.File.pathSeparator)
      def compiled(source: String): (Step, File) = {
        val obj = ctx.staging / s"$source.o"
        (Step.run(ctx.clang, "-c", ctx.source / s"$source.c", "-I", include, "-o", obj), obj)
      }
      val headers =
        if (Toolchain.windows(ctx))
          Seq(
            Step.copy(headersCmd, ctx.staging / "bin" / "headers.cmd"),
            Step
              .run("headers", ctx.source / "include" / "answer.h", include)
              .env("PATH" -> ((ctx.staging / "bin").getAbsolutePath +: Toolchain.path).mkString(java.io.File.pathSeparator)))
        else Seq(Step.copy(ctx.source / "include", include))
      val libraries = Seq("base", "answer").map { source =>
        val (compile, obj) = compiled(source)
        val library = Toolchain.archive(ctx, source)
        (Seq(compile, Toolchain.archived(ctx, name, library, obj).env("PATH" -> path)), library)
      }
      Recipe((headers ++ libraries.flatMap(_._1))*).libraries(libraries.map(_._2)*).includes(include)
    }
  )
}

val cmdStep = taskKey[Unit]("assert headers.cmd ran on Windows: the answer.h it copies is in the staging")
cmdStep := Def.uncached {
  val log = streams.value.log
  if (scala.util.Properties.isWin) {
    val written = (target.value / "snx" / "vendored" / "main" * "*" / "include" / "answer.h").get()
    assert(written.nonEmpty, "headers.cmd copied no answer.h into the staging")
    log.info(s"snx vendored/command: headers.cmd copied ${written.mkString}")
  } else log.info("snx vendored/command: headers.cmd runs on Windows only; skipped on this host")
}
