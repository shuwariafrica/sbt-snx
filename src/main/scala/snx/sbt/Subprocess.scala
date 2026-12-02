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

import sbt.util.Logger

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

import scala.jdk.CollectionConverters.*
import scala.util.Using

// Runs a process sbt may cancel. sbt cancels a task by interrupting its thread, and scala.sys.process's `!` gives up
// its wait on the interrupt with the process, and those it started, still running.
private[sbt] object Subprocess:

  enum Output derives CanEqual:
    // Stdout lines at info, stderr lines at warn.
    case Logged(log: Logger)
    // Copied as bytes to sbt's System.out and System.err, which route to the terminal the command came from.
    case Console

  // How long, in milliseconds, a cancelled tree has to exit on a polite stop before it is killed.
  final private val grace = 2000L

  // The exit code, once the process has exited and its output has been delivered. An interrupt stops the process
  // and every process it started, then propagates.
  def run(command: Seq[String], directory: Option[File], environment: Seq[(String, String)], output: Output): Int =
    val builder = new ProcessBuilder(command.asJava)
    directory.foreach(builder.directory)
    environment.foreach((name, value) => builder.environment.nn.put(name, value))
    val process = builder.start().nn
    val pumps = output match
      case Output.Logged(log) =>
        Seq(pump(process.getInputStream.nn, lines(log.info(_))), pump(process.getErrorStream.nn, lines(log.warn(_))))
      case Output.Console =>
        Seq(pump(process.getInputStream.nn, copy(System.out.nn)), pump(process.getErrorStream.nn, copy(System.err.nn)))
    try
      val exit = process.waitFor()
      pumps.foreach(_.join())
      exit
    catch
      case interrupted: InterruptedException =>
        stop(process)
        throw interrupted // scalafix:ok DisableSyntax.throw

  private def lines(sink: String => Unit)(in: InputStream): Unit =
    new BufferedReader(new InputStreamReader(in)).lines().nn.forEach(line => sink(line.nn))

  private def copy(to: OutputStream)(in: InputStream): Unit =
    val _ = in.transferTo(to)

  private def pump(from: InputStream, to: InputStream => Unit): Thread =
    val thread = new Thread(() => Using.resource(from)(to))
    thread.setDaemon(true)
    thread.start()
    thread

  private def stop(process: Process): Unit =
    // Listed before any is stopped: a process whose parent has exited is no longer among its descendants.
    val tree = process.descendants().nn.toList.nn.asScala.toList :+ process.toHandle.nn
    tree.foreach(_.destroy())
    try settle(tree)
    finally
      val survivors = tree.filter(_.isAlive)
      survivors.foreach(_.destroyForcibly())
      // A forced stop is only requested; waiting for it means the task ends with the tree gone.
      settle(survivors)

  private def settle(tree: Seq[ProcessHandle]): Unit =
    val exited = CompletableFuture.allOf(tree.map(_.onExit().nn)*).nn.thenApply(_ => ()).nn
    val _ = exited.completeOnTimeout((), grace, TimeUnit.MILLISECONDS).nn.get()
end Subprocess
