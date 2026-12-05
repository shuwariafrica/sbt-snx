enablePlugins(SNXPlugin)

scalaVersion := sys.props("scala.version")

SNX.deliverable := Executable

// A vendored Git source cloned from a local repository (created offline by setupRepo, no network) at the pinned tag
// v1, built with CMake and linked into the binary. The file URI is built via Path.toUri so it is well-formed on
// every OS (file:///... including a Windows drive letter), keeping the fixture host-agnostic; without the trailing
// slash it gains once the directory exists, so the URI is the same before and after setupRepo.
val repository = settingKey[String]("the answer repository's URI")
repository := (target.value / "answer-repo").toPath.toUri.toString.stripSuffix("/")
val answerRef = settingKey[String]("the ref the answer library is vendored at")
answerRef := "v1"
SNX.libraries += NativeLibrary("answer", Vendored.git(repository.value, answerRef.value).cmake("answer"))

// Build a throwaway git repo where tag v1 returns 42 but a LATER commit on the default branch returns 0. So a run
// printing 42 proves the plugin checked out the pinned ref v1, not HEAD - the behaviour that distinguishes
// git(uri, ref) from a plain clone. Offline (no network); signing forced off so a global signing config needs no key.
val setupRepo = taskKey[Unit]("create a local git repo where tag v1 returns 42 and a later HEAD returns 0")
setupRepo := {
  val repo = target.value / "answer-repo"
  IO.delete(repo)
  IO.copyDirectory(baseDirectory.value / "answer-src", repo)
  def git(args: String*): Unit = {
    val rc = scala.sys.process.Process("git" +: args, repo).!
    if (rc != 0) sys.error(s"git ${args.mkString(" ")} failed in $repo")
  }
  git("init", "-q")
  git("add", ".")
  git("-c", "user.email=snx@example.com", "-c", "user.name=snx", "-c", "commit.gpgSign=false", "commit", "-q", "-m", "answer 42")
  git("-c", "tag.gpgSign=false", "-c", "tag.forceSignAnnotated=false", "tag", "v1")
  IO.write(repo / "answer.c", "#include \"answer.h\"\n\nint snx_answer(void) { return 0; }\n")
  git("-c", "user.email=snx@example.com", "-c", "user.name=snx", "-c", "commit.gpgSign=false", "commit", "-aqm", "answer 0")
  streams.value.log.info(s"snx vendored/git: created repo at $repo (tag v1 -> 42, HEAD -> 0)")
}

def vendored(target: File): File = target / "snx" / "vendored" / "main"

val removeClones = taskKey[Unit]("delete the Git clones")
removeClones := Def.uncached(IO.delete(vendored(target.value) / "clones"))

// Everything the plugin keeps under target, as `clean` leaves it.
val removeVendored = taskKey[Unit]("delete every vendored directory under target")
removeVendored := Def.uncached(IO.delete(target.value / "snx"))

// Move the repository away, so its URI no longer reaches a repository: the remote is unreachable.
val hideRepo = taskKey[Unit]("move the answer repository away from its URI")
hideRepo := Def.uncached {
  val _ = java.nio.file.Files.move((target.value / "answer-repo").toPath, (target.value / "answer-repo-away").toPath)
}

// expectFetchFailed <fragment...>: the configuration fails, a cause is a FetchFailed naming the library, the
// repository and the ref, and its message holds the fragment.
val expectFetchFailed = inputKey[Unit]("assert the native configuration fails to fetch, saying the given fragment")
expectFetchFailed := Def.uncached {
  val fragment = complete.DefaultParsers.spaceDelimited("<fragment>").parsed.mkString(" ")
  val (uri, ref) = (repository.value, answerRef.value)
  (Compile / SNX.config).result.value match {
    case Result.Value(_) => sys.error("expected the configuration to fail with FetchFailed, but it resolved")
    case Result.Inc(cause) =>
      val failed = Incomplete.allExceptions(cause).toSeq.collect { case error: snx.SNXError.FetchFailed => error.getMessage }
      assert(failed.nonEmpty, s"no FetchFailed among the failure's causes: ${Incomplete.allExceptions(cause).mkString("; ")}")
      assert(
        failed.exists(m => Seq(fragment, s"'$uri'", s"'$ref'", "snx: vendored library 'answer'").forall(m.contains)),
        s"no FetchFailed names the library, '$uri' and '$ref' and says '$fragment': ${failed.mkString("; ")}")
      streams.value.log.info(s"snx vendored/git: ${failed.head}")
  }
}
