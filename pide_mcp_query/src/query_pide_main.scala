/*  Title:      pide_mcp_query/src/query_pide_main.scala

Optional query endpoint for the lifetime of the upstream PIDE AI server
(`isabelle pide_ai`) or its MCP front end (`isabelle pide_mcp`).
*/

package isabelle.query.pide_mcp

import scala.language.unsafeNulls

import isabelle.{Command_Line, Isabelle_Tool}
import isabelle.pide.ai.PIDE_AI
import isabelle.pide.mcp.PIDE_MCP
import isabelle.query.Query_Host


object Query_PIDE_Main {
  def run_tool(tool: Isabelle_Tool, args: Array[String]): Unit =
    Command_Line.tool {
      // The usual help invocation needs no endpoint. Leave parsing to upstream.
      val arguments = args.toList
      if (arguments == List("-?")) tool.body(arguments)
      else {
        // Upstream Getopts calls sys.exit on usage errors, bypassing finally.
        Runtime.getRuntime.addShutdownHook(
          new Thread(new Runnable { def run(): Unit = Query_Host.stop() }, "query_pide_shutdown"))
        Query_Host.with_host("pide") { tool.body(arguments) }
      }
    }

  def main(args: Array[String]): Unit = run_tool(PIDE_MCP.isabelle_tool, args)
}

object Query_PIDE_AI_Main {
  def main(args: Array[String]): Unit =
    Query_PIDE_Main.run_tool(PIDE_AI.isabelle_tool, args)
}
