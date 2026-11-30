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

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

// The runner against real processes: the JDK running Tree.java, which is portable across the hosts CI runs on.
class SubprocessSuite extends munit.FunSuite:

  private val directory: File = Files.createTempDirectory("snx-subprocess").nn.toRealPath().nn.toFile.nn
  private val jvm = new File(System.getProperty("java.home"), if scala.util.Properties.isWin then "bin/java.exe" else "bin/java")
  private val tree =
    val file = new File(directory, "Tree.java")
    val _ = Files.write(
      file.toPath,
      """import java.nio.file.*;
        |public class Tree {
        |  public static void main(String[] a) throws Exception {
        |    switch (a[0]) {
        |      case "speak" -> {
        |        System.out.println(System.getenv("SNX_PROBE"));
        |        System.out.println(Path.of("").toAbsolutePath());
        |        System.err.println("err");
        |        System.exit(3);
        |      }
        |      case "tree" -> {
        |        Path stopped = Path.of(a[2]);
        |        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        |          try { Files.writeString(stopped, "stopped"); } catch (Exception e) { throw new RuntimeException(e); }
        |        }));
        |        String java = ProcessHandle.current().info().command().get();
        |        Process child = new ProcessBuilder(java, a[1], "stubborn").start();
        |        new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream())).readLine();
        |        System.out.println(ProcessHandle.current().pid());
        |        System.out.println(child.pid());
        |        System.out.flush();
        |        child.waitFor();
        |      }
        |      case "stubborn" -> {
        |        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
        |          try { Thread.sleep(300_000); } catch (InterruptedException e) { }
        |        }));
        |        System.out.println("ready");
        |        System.out.flush();
        |        Thread.sleep(300_000);
        |      }
        |      default -> throw new IllegalArgumentException(a[0]);
        |    }
        |  }
        |}
        |""".stripMargin.getBytes(StandardCharsets.UTF_8)
    )
    file.getAbsolutePath.nn
  end tree

  final private class Lines(expected: Int) extends sbt.util.Logger:
    val lines = new ConcurrentLinkedQueue[String]
    val arrived = new CountDownLatch(expected)
    def trace(t: => Throwable): Unit = ()
    def success(message: => String): Unit = ()
    def log(level: sbt.util.Level.Value, message: => String): Unit =
      val _ = lines.add(s"$level $message")
      arrived.countDown()

  test("a run returns its exit code, in its directory and environment, stdout logged at info and stderr at warn"):
    val log = Lines(3)
    val at = new File(directory, "cwd")
    val _ = at.mkdirs()
    val exit =
      Subprocess.run(Seq(jvm.getAbsolutePath.nn, tree, "speak"), Some(at), Seq("SNX_PROBE" -> "probed"), Subprocess.Output.Logged(log))
    assertEquals(exit, 3)
    val out = log.lines.asScala.toList.collect { case s"info $line" => line }
    assertEquals(out.headOption, Some("probed"))
    assertEquals(out.drop(1).map(new File(_).getCanonicalFile), List(at.getCanonicalFile))
    assertEquals(log.lines.asScala.toList.filterNot(_.startsWith("info ")), List("warn err"))

  // The child holds out against a polite stop by keeping its shutdown hook running, so only the forced stop ends it.
  // Windows has no polite stop for a process: destroy() there terminates it at once and runs no hook.
  test("an interrupted run stops the process politely and the process it started by force, then propagates the interrupt"):
    val log = Lines(2)
    val stopped = new File(directory, "stopped")
    val outcome = new AtomicReference[String]("still running")
    val runner = new Thread(() =>
      try
        val exit = Subprocess.run(
          Seq(jvm.getAbsolutePath.nn, tree, "tree", tree, stopped.getAbsolutePath.nn),
          None,
          Seq.empty,
          Subprocess.Output.Logged(log))
        outcome.set(s"exited $exit")
      catch case _: InterruptedException => outcome.set("interrupted"))
    runner.start()
    val arrived = log.arrived.await(60, TimeUnit.SECONDS)
    // Taken while the tree runs, so a pid reused once its process has exited is never stopped below.
    val handles =
      log.lines.asScala.toList.collect { case s"info $pid" => pid }.flatMap(_.toLongOption).flatMap(ProcessHandle.of(_).nn.toScala)
    try
      assert(arrived, s"no pids from the tree: ${log.lines}")
      assertEquals(handles.count(_.isAlive), 2)
      runner.interrupt()
      runner.join(30_000)
      assertEquals(outcome.get, "interrupted")
      assertEquals(handles.filter(_.isAlive).map(_.pid), Nil)
      assertEquals(stopped.isFile, !scala.util.Properties.isWin)
    finally
      // Where an assertion failed before the interrupt, the runner is still waiting on the tree.
      runner.interrupt()
      runner.join(30_000)
      handles.foreach(_.destroyForcibly())
end SubprocessSuite
