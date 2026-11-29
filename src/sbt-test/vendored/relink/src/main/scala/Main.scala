import scala.scalanative.unsafe.*

@extern object answer:
  def snx_answer(): CInt = extern

object Main:
  def main(args: Array[String]): Unit =
    println(s"snx-answer=${answer.snx_answer()}")
