/*  Title:      query_base/src/usage.scala

The usage family: `callers`, `callees`, `deps`, `uses`, `refs`, `graph`,
`unused`, `methods`.

Above `commands` and `graph`, below the CLI.  Everything here asks the same
question in different directions — who uses what — and each verb takes an
already-loaded index and prints; none of them loads the index or reads argv.

Two graphs, deliberately kept apart because the difference is the point:

  * the CITATION graph (`Usage_Graph.build_call_graph`) is entry-level — which
    lemma's proof body names which fact.  `callers` / `callees` read one node
    of it, `refs` rolls it up per theory, `unused` asks which nodes have no
    in-edge, `graph citation` serialises the whole thing.
  * the IMPORT graph is theory-level — which theory's header names which
    theory.  `deps` / `uses` read one node of it, `graph imports` serialises
    it.  It is a statement of intent; comparing it against the citation graph
    is what `refs` exists for.
*/

package isabelle.query

import scala.language.unsafeNulls


import isabelle.*

import java.util.regex.Pattern

import scala.collection.mutable


/* Just enough JSON to reproduce `json.dumps(…, indent=2, sort_keys=True,
   ensure_ascii=False)` byte for byte: two-space indent, `": "` between key and
   value, keys sorted, and only `"`, `\` and the C0 controls escaped — a
   non-ASCII character is written raw, which for a corpus full of `\<^sub>`
   spellings is the difference between readable output and a wall of `\u`. */
object Json {
  sealed abstract class T
  final case class Str(s: String) extends T
  final case class Num(n: Long) extends T
  final case class Bool(b: Boolean) extends T
  final case class Arr(items: List[T]) extends T
  final case class Obj(fields: List[(String, T)]) extends T

  def quote(s: String): String = {
    val buf = new StringBuilder
    buf += '"'
    for (c <- s) {
      c match {
        case '"' => buf ++= "\\\""
        case '\\' => buf ++= "\\\\"
        case '\b' => buf ++= "\\b"
        case '\f' => buf ++= "\\f"
        case '\n' => buf ++= "\\n"
        case '\r' => buf ++= "\\r"
        case '\t' => buf ++= "\\t"
        case _ =>
          if (c < 0x20) buf ++= "\\u%04x".format(c.toInt) else buf += c
      }
    }
    buf += '"'
    buf.toString
  }

  def render(t: T, indent: Int = 0): String = {
    val pad = "  " * indent
    val pad1 = "  " * (indent + 1)
    t match {
      case Str(s) => quote(s)
      case Num(n) => n.toString
      case Bool(b) => if (b) "true" else "false"
      case Arr(Nil) => "[]"
      case Arr(items) =>
        items.map(i => pad1 + render(i, indent + 1)).mkString("[\n", ",\n", "\n" + pad + "]")
      case Obj(Nil) => "{}"
      case Obj(fields) =>
        fields.sortBy(_._1).map(kv => pad1 + quote(kv._1) + ": " + render(kv._2, indent + 1))
          .mkString("{\n", ",\n", "\n" + pad + "}")
    }
  }
}


object Usage {
  private def pad_right(s: String, w: Int): String =
    if (s.length >= w) s else s + (" " * (w - s.length))

  private def pad_left(s: String, w: Int): String =
    if (s.length >= w) s else (" " * (w - s.length)) + s

  private val EM_DASH = Render.EM_DASH


  /* ------------------------------------------------------------------ */
  /* the import graph: deps / uses                                      */
  /* ------------------------------------------------------------------ */

  /* A raw `imports`-clause token mapped to the bare in-project theory it
     denotes, or `None` if it is external.  A genuinely external import
     (`HOL-Library.FuncSet`) names no in-project theory by either spelling, so
     it stays `None` and the caller keeps the RAW token for the
     `[out-of-project]` line.

     The rule itself lives in `Reach`, which needs it before this file exists;
     this is the section-map spelling of the same membership test, kept because
     `deps` wants the section it resolved to. */
  def resolve_import(imp: String, by_theory: Map[String, Theory_Section]
  ): Option[String] = Reach.resolve_import(imp, by_theory.contains)

  /* `{theory: depth}` over the in-project imports graph from `start`; depth 0
     is a DIRECT import, and `start` itself is excluded.  Every import that does
     not resolve to a loaded theory is collected into `out_of_project` rather
     than walked — a side effect of the lazy neighbour callback, which is why
     one BFS can serve both this and the stored reverse adjacency. */
  def import_depths(start: String, by_theory: Map[String, Theory_Section],
    out_of_project: Option[mutable.Set[String]] = None
  ): Map[String, Int] = {
    /* SINGLE-VALUED, like the `deps` output it feeds: where a theory name is
       declared twice this walks the last-wins section.  The visibility FILTER
       cannot afford that narrowing and does not make it — see `Reach.build`. */
    def imports_of(name: String): List[String] =
      by_theory.get(name) match {
        case None => Nil
        case Some(sec) =>
          val children = new mutable.ListBuffer[String]
          for (imp <- Discovery.thy_imports(sec.path))
            resolve_import(imp, by_theory) match {
              case None => out_of_project.foreach(_ += imp)
              case Some(child) => children += child
            }
          children.toList
      }
    Usage_Graph.bfs_depths(imports_of, List(start), seed_depth = -1) - start
  }

  def cmd_deps(out: Out, err: Out, sections: List[Theory_Section], theory: String,
    reverse: Boolean = false, recursive: Boolean = false
  ): Unit = {
    Commands.resolve_theory(sections, theory) match {
      case None => Commands.fail_subject(out, err, s"no theory '$theory'")
      case Some(target) =>
        val by_theory = Usage_Graph.sections_by_theory(sections)

        def emit(found: Map[String, Int]): Unit =
          for ((name, depth) <- found.toList.sortBy(kv => (kv._2, kv._1))) {
            val sec = by_theory(name)
            val tag = if (depth == 0) "  [direct]" else s"  [depth $depth]"
            out.println(s"  $name  (${sec.thy_lines} src lines, " +
              s"${sec.entries.length} entries)$tag")
          }

        val scope = if (recursive) "transitively" else "directly"

        if (reverse) {
          /* Invert the in-project adjacency: child -> the theories that import
             it.  The reverse direction needs the whole graph regardless of
             depth, so the full scan is unavoidable. */
          val rev = mutable.LinkedHashMap.empty[String, mutable.ListBuffer[String]]
          for (s <- sections) rev(s.theory) = new mutable.ListBuffer[String]
          for (s <- sections; imp <- Discovery.thy_imports(s.path))
            resolve_import(imp, by_theory).foreach(r => rev(r) += s.theory)
          val found =
            if (recursive)
              Usage_Graph.bfs_depths(n => rev.get(n).map(_.toList).getOrElse(Nil),
                List(target.theory), seed_depth = -1) - target.theory
            else rev.get(target.theory).map(_.map(_ -> 0).toMap).getOrElse(Map.empty)
          if (found.isEmpty)
            out.println(s"No in-project theory imports ${target.theory} ($scope).")
          else {
            out.println(s"Theories that import ${target.theory} ($scope):")
            emit(found)
          }
        }
        else {
          /* Forward.  Direct: the target's own import line.  Recursive: a lazy
             BFS over the imports graph.  An out-of-project import is a direct
             edge either way, so it shows in both modes. */
          val out_of_project = mutable.LinkedHashSet.empty[String]
          val in_project = mutable.LinkedHashMap.empty[String, Int]
          if (recursive)
            in_project ++= import_depths(target.theory, by_theory, Some(out_of_project))
          else
            for (imp <- Discovery.thy_imports(target.path))
              resolve_import(imp, by_theory) match {
                case None => out_of_project += imp
                case Some(r) => if (r != target.theory) in_project(r) = 0
              }

          if (in_project.isEmpty && out_of_project.isEmpty)
            out.println(s"${target.theory} has no upstream dependencies.")
          else {
            val header =
              if (recursive) "Import-transitive dependencies" else "Direct imports"
            out.println(s"$header of ${target.theory}:")
            emit(in_project.toMap)
            for (name <- out_of_project.toList.sorted)
              out.println(s"  $name  [out-of-project]")
          }
        }
    }
  }


  /* ------------------------------------------------------------------ */
  /* refs                                                               */
  /* ------------------------------------------------------------------ */

  /* What a theory REFERENCES, rolled up from the citation graph: the
     complement of `theory --names`, which lists what a theory EXPORTS.

     Finer-grained than `deps` / `uses`, and the difference is the point.  Those
     work at the `imports`-clause level — theory A declares that it imports B,
     a statement of intent.  This works at the citation level: which entries A's
     proofs actually invoke.  Comparing the two surfaces an import that is
     declared but never used, and the converse — a theory whose facts are cited
     without being imported directly.

     Ownership is resolved through the CITING theory's own import closure, not
     globally: a name may be declared in several theories and the citing theory
     can only see some of them.  A local declaration wins, then the nearest by
     import depth, and only failing both does an arbitrary declaration get the
     credit.  AODV declares each of its theories again under `variants/`, so
     crediting the first in load order reported `Aodv_Loop_Freedom` as citing
     nothing from either of its two direct imports — the precise opposite of the
     truth, in the output whose whole purpose is that comparison.

     One approximation remains, inherited from the name-level graph: counts are
     CITING ENTRIES, not citation sites. */
  def cmd_refs(out: Out, err: Out, sections: List[Theory_Section], theory: String,
    flags: Flags, namespace: Namespace.Table = Namespace.census,
    graphs: Usage_Graph.Graph_Cache = new Usage_Graph.Graph_Cache
  ): Unit = {
    Commands.resolve_theory(sections, theory) match {
      case None => Commands.fail_subject(out, err, s"no theory '$theory'")
      case Some(target) =>
        val g = graphs(sections, flags.drop_names_upto, reach = flags.reach,
          namespace = namespace)
        val by_theory = Usage_Graph.sections_by_theory(sections)
        val own = target.theory
        val closure = import_depths(own, by_theory)

        /* Every theory declaring each name, not just the first — the whole
           point is to choose among them per citing theory. */
        val declared_in = mutable.LinkedHashMap.empty[String, mutable.ListBuffer[String]]
        for (sec <- sections; e <- sec.entries)
          declared_in.getOrElseUpdate(e.name, new mutable.ListBuffer) += sec.theory

        def owner_of(name: String): String =
          declared_in.get(name) match {
            case None => own
            case Some(cands) =>
              if (cands.contains(own)) own      // a local declaration shadows an import
              else {
                val visible = cands.toList.filter(closure.contains).map(c => (closure(c), c))
                if (visible.nonEmpty) visible.min._2 else cands.head
              }
          }

        val tally = mutable.LinkedHashMap.empty[String, Int]
        for (e <- target.entries; callee <- g.callees.getOrElse(e.name, Set.empty))
          tally(callee) = tally.getOrElse(callee, 0) + 1

        val groups = mutable.LinkedHashMap.empty[String, mutable.ListBuffer[(String, Int)]]
        for ((name, n) <- tally) {
          val owner = owner_of(name)
          if (!(flags.external && owner == own))
            groups.getOrElseUpdate(owner, new mutable.ListBuffer) += ((name, n))
        }
        val sorted_groups =
          groups.map(kv => kv._1 -> kv._2.toList.sortBy(p => (-p._2, p._1))).toMap

        val total = sorted_groups.values.map(_.length).sum
        if (flags.mode == "count") out.println(total.toString)
        else if (flags.mode == "names")
          /* Bare names, one per line, so the output pipes straight back into
             another query call.  Unique already: the tally is keyed by name. */
          for (name <- sorted_groups.values.flatMap(_.map(_._1)).toList.sorted)
            out.println(name)
        else if (total == 0) {
          val scope = if (flags.external) "cross-theory " else ""
          out.println(s"$own makes no ${scope}references.")
        }
        else {
          /* The import clause, for the declared-vs-used comparison.
             Out-of-project imports are not in the closure: their entries are
             not indexed, so no citation of them could ever appear here and
             calling them unreferenced would be an artefact of what query loads,
             not a fact about the theory. */
          val declared = closure.filter(_._2 == 0).keySet
          val cited = sorted_groups.keySet - own

          out.println(s"$own references $total name(s) " +
            s"from ${sorted_groups.size} theory/theories:\n")
          val order = groups.keys.toList.sortBy(t =>
            (if (t == own) 1 else 0, -sorted_groups(t).length, t))
          val width = order.map(_.length).max
          val notes = order.map { t =>
            t -> (
              if (t == own) "[self]"
              else if (closure.get(t).contains(0)) "[direct import]"
              else closure.get(t) match {
                case Some(d) => s"[import depth $d]"
                case None => "[not imported]"
              })
          }.toMap
          val note_w = notes.values.map(_.length).max
          for (owner <- order) {
            out.println(s"  ${pad_right(owner, width)}  ${pad_right(notes(owner), note_w)}  " +
              sorted_groups(owner).length)
            for ((name, n) <- sorted_groups(owner)) out.println(s"      $name  ($n)")
            out.println()
          }

          val unused = (declared -- cited).toList.sorted
          if (unused.nonEmpty)
            out.println(s"  Direct imports no citation reaches (${unused.length}): " +
              unused.mkString(", "))
          val indirect = (cited -- declared).toList.sorted
          if (indirect.nonEmpty)
            out.println(s"  Cited but not directly imported (${indirect.length}): " +
              indirect.mkString(", "))
        }
    }
  }


  /* ------------------------------------------------------------------ */
  /* callers / callees                                                  */
  /* ------------------------------------------------------------------ */

  /* Proof-body usages of one name across every theory, filtering out: the
     definition site itself; prose (`text` blocks, headings, preambles, comment
     regions); an antiquotation-only mention (`@{thm name}`), where the name is
     documentation rather than a call; and — when the name is also a proof
     method or attribute — a line that merely INVOKES it, which is the method
     doing its job and not a reference to the entry that shares its name.

     `external` additionally skips every FILE that defines the name, for the
     "is anything OUTSIDE Foo using Foo's primitives?" audit — the file, not
     every file that happens to share its theory name [name-is-not-identity].

     And a theory that cannot SEE any declaration of the name is skipped
     outright (`Reach`): over a corpus that declares one word many times, a
     match in a tree that imports none of them is a different `rev`.

     A hit carries its OWN section, not just the theory name.  Everything
     downstream wants the file — the owner column, the context lines, the
     locus label — and re-deriving it from the name through
     `sections_by_theory` is the fourth instance of the collapse the three
     indexes above just moved off [name-is-not-identity]. */
  def find_callers(sections: List[Theory_Section], name: String,
    external: Boolean = false, reach: String = Reach.DEFAULT_MODE,
    namespace: Namespace.Table = Namespace.census
  ): List[(Theory_Section, Int, String)] = {
    val word_re = Py.compile(Commands.isa_word_pattern(name))
    val antiq_re =
      Py.compile("""@\{(?:text|thm|term|const)\s+["']?""" + Py.re_escape(name) + """["']?\}""")

    val all_def_sites = Usage_Graph.build_def_sites(sections, Some(Set(name)))
    val def_paths = all_def_sites.filter(_._2.nonEmpty).keySet
    val text_ranges = Usage_Graph.noise_ranges(sections)
    /* The caller's table, not a global: whether `auto` is a method or a fact
       is a property of the PROJECT this call is about. */
    val shadowed = namespace.non_citation(name)
    val reachable = Reach.site_filter(sections, name, reach)

    val results = new mutable.ListBuffer[(Theory_Section, Int, String)]
    for (sec <- sections if !(external && def_paths(sec.path)) && reachable(sec.theory)) {
      /* Decide on the redacted view, report the raw one: a mention inside a
         comment / `\<^cancel>` / inline ML body is not a use even when live
         proof text shares its line, but the hit we print is the user's line. */
      val lines = sec.live_source
      val raw = sec.source
      val t_mask = Entries.line_mask(lines.length, text_ranges.getOrElse(sec.path, Nil))
      val d_ranges =
        all_def_sites.getOrElse(sec.path, Map.empty).getOrElse(name, Nil)
      var line_no = 1
      while (line_no <= lines.length) {
        val line = lines(line_no - 1)
        if (Py.found(word_re, line) &&
          !d_ranges.exists(r => r._1 <= line_no && line_no <= r._2) &&
          !t_mask(line_no)) {
          val stripped = antiq_re.matcher(line).replaceAll("")
          if (Py.found(word_re, stripped) &&
            !(shadowed && Usage_Graph.shadowed_uses_on_line(line, Set(name)).isEmpty))
            results += ((sec, line_no, Py.rstrip(raw(line_no - 1))))
        }
        line_no += 1
      }
    }
    results.toList
  }

  /* Shared rendering for `callers -r` and `callees -r`.  `resolve` names the
     declarations a row stands for, and one row is printed per declaration
     [callee-attribution]: the graph is keyed by name, so which declaration a
     node is depends on who is asking (`Reach.seen_from`, `Reach.seeing`).  A
     row's theory is the locus label, so it names one file [disambig-loci]. */
  private def render_graph_results(out: Out, sections: List[Theory_Section],
    reachable: Map[String, Int], label: String, seed: String, flags: Flags,
    resolve: String => Reach.Declarations
  ): Unit = {
    if (flags.mode == "count") out.println(reachable.size.toString)
    else if (reachable.isEmpty) out.println(s"No ${label}s found for '$seed'.")
    else {
      val labels = Render.locus_labels(sections)
      def thy(sec: Theory_Section): String = labels.getOrElse(sec.path, sec.theory)
      if (flags.mode == "names")
        for (name <- reachable.keys.toList.sorted)
          resolve(name) match {
            case Nil => out.println(s"  $name")
            case ds => for ((sec, e) <- ds) out.println(s"  $name (${e.tag}) $EM_DASH ${thy(sec)}")
          }
      else {
        out.println(s"${reachable.size} transitive $label(s) of $seed:\n")
        for ((name, depth) <- reachable.toList.sortBy(kv => (kv._2, kv._1))) {
          val indent = "  " * (depth + 1)
          resolve(name) match {
            case Nil => out.println(s"$indent$name")
            case ds =>
              for ((sec, e) <- ds)
                out.println(s"$indent$name (${e.tag}) $EM_DASH ${thy(sec)} [L${e.thy_line}]")
          }
        }
      }
    }
  }

  /* `callers -f tsv`: one row per caller, each naming its subject
     [callers-tsv].  Columns: subject, caller, tag, theory, session, depth,
     locus; no header, so several subjects concatenate into one table.  The
     block output names its subject only when there are no callers, so a
     script had to attribute blocks by position -- and recovered each caller's
     SESSION by globbing theory files, a fact the section already holds.

     A row is (caller, depth, site): `site` is (section, line, enclosing
     entry) for a located hit -- plain `callers`, depth 1, or a `<toplevel>`
     closure member located by `toplevel_site` -- and None for an entry in the
     closure, which is placed at its declaration(s) as `resolve` names them --
     `Reach.seeing`, one row per declaration whose theory can reach the
     subject, so a name declared twice is not placed in a theory that cannot
     [callee-attribution].
     The theory is the locus label, qualified only as far as it must be, so
     the locus pastes back into `enclosing`.

     A citation no entry owns is tagged TOPLEVEL and named `LABEL:<toplevel>`
     in both modes, with its theory and session filled (upstream fcdc879).
     Plain mode passes its caller as None and the name is minted here from the
     label; `-r` passes the graph's node name. */
  private def callers_tsv(out: Out, sections: List[Theory_Section], subject: String,
    flags: Flags,
    rows: List[(Option[String], Int, Option[(Theory_Section, Int, Option[Entry])])],
    resolve: String => List[(Theory_Section, Entry)]
  ): Unit = {
    if (flags.mode == "count") { out.println(s"$subject\t${rows.length}"); return }
    val labels = Render.locus_labels(sections)
    for ((caller, depth, site) <- rows) {
      val located: List[(Theory_Section, Int, String)] =
        site match {
          case Some((sec, line, encl)) => List((sec, line, encl.map(_.tag).getOrElse("TOPLEVEL")))
          case None =>
            caller.toList.flatMap(resolve).map { case (sec, e) => (sec, e.thy_line, e.tag) }
        }
      if (located.isEmpty)
        out.println(s"$subject\t${caller.getOrElse("")}\t\t\t\t$depth\t")
      for ((sec, line, tag) <- located) {
        val thy = labels.getOrElse(sec.path, sec.theory)
        val who = caller.getOrElse(s"$thy:<toplevel>")
        out.println(s"$subject\t$who\t$tag\t$thy\t${sec.session.getOrElse("")}\t" +
          s"$depth\t$thy:$line")
      }
    }
  }

  /* Where a `<toplevel>` closure member cites its way in, or None for an
     entry (located at its declaration instead).  A synthetic caller has no
     declaration line, and its first citation of anything may have nothing to
     do with the subject; its locus is its first citation of a name ONE STEP
     NEARER the subject -- the edge that put it in the closure at this depth
     (upstream fcdc879). */
  private def toplevel_site(g: Usage_Graph.Call_Graph, depths: Map[String, Int],
    node: String, depth: Int
  ): Option[(Theory_Section, Int, Option[Entry])] =
    g.toplevel.get(node).flatMap { case (sec, first) =>
      first.collect { case (m, line) if depths.get(m).contains(depth - 1) => line }
        .minOption.map(line => (sec, line, None))
    }

  def cmd_callers(out: Out, err: Out, sections: List[Theory_Section], name0: String,
    flags: Flags, namespace: Namespace.Table = Namespace.census,
    graphs: Usage_Graph.Graph_Cache = new Usage_Graph.Graph_Cache
  ): Unit = {
    val tsv = flags.fmt == "tsv"
    val subject = name0          // as typed: what a TSV row is attributed to
    var name = name0
    if (flags.recursive) {
      val g = graphs(sections, flags.drop_names_upto, reach = flags.reach,
        namespace = namespace)
      if (!g.all_names(name)) {
        Commands.resolve_binding(sections, name) match {
          case Some((parent, how)) =>
            /* A note, not an answer: in a table it would be a malformed row, so
               there it goes to stderr [callers-tsv]. */
            (if (tsv) err else out).println(
              s"# '$name' is $how $parent; recursive caller closure " +
              s"operates at the $parent (entry) level.")
            name = parent
          case None =>
            /* Only the RECURSIVE branch: the closure walks the entry index and
               a name that is not in it has no closure to walk.  The plain scan
               below asks a different question — how many times does this token
               appear — and zero is a truthful answer to it whether or not the
               name is declared [unresolved-subject]. */
            Commands.fail_subject(out, err, s"'$name' is not in the entry index")
        }
      }
      val depths = Usage_Graph.bfs_depths(n => g.callers.getOrElse(n, Set.empty), List(name))
      val resolve = Reach.seeing(sections, name, flags.reach)
      if (tsv) {
        /* The seed stays in `depths` until here: `toplevel_site` reads the
           depth-0 row to locate a depth-1 `<toplevel>` caller. */
        val rows =
          for ((n, d) <- depths.toList.sortBy(kv => (kv._2, kv._1)) if n != name)
            yield (Some(n), d, toplevel_site(g, depths, n, d))
        callers_tsv(out, sections, subject, flags, rows, resolve)
      }
      else render_graph_results(out, sections, depths - name, "caller", name, flags, resolve)
    }
    else {
      val hits = find_callers(sections, name, external = flags.external,
        reach = flags.reach, namespace = namespace)
      if (tsv) {
        val rows = hits.map { case (sec, line_no, _) =>
          val encl = Commands.enclosing_entry(sec, line_no)
          (encl.map(_.name), 1, Some((sec, line_no, encl)))
        }
        callers_tsv(out, sections, subject, flags, rows, _ => Nil)
      }
      else if (flags.mode == "count") out.println(hits.length.toString)
      else if (hits.isEmpty) out.println(s"No callers found for '$name'.")
      else {
        /* Align the loci into a column; each is a clean `theory:line` that
           pastes into `enclosing` / `lines` / an editor — and is qualified far
           enough to name ONE theory, so what pastes back is the theory the row
           was found in [disambig-loci].  The owner and the context lines come
           from the hit's OWN section, never from a name-keyed lookup
           [name-is-not-identity]. */
        val labels = Render.locus_labels(sections)
        def thy(sec: Theory_Section): String = labels.getOrElse(sec.path, sec.theory)
        val loci = hits.map(h => s"${thy(h._1)}:${h._2}")
        val loc_w = loci.map(_.length).max
        /* Every declaration of the name, bound names included: `callers` scans
           for a token, and `datatype col = mono2 | ...` declares `mono2` as
           surely as a `definition` does.  Each entry once, in load order. */
        val decls =
          for (sec <- sections; e <- sec.entries if e.name == name || e.bound_names.contains(name))
            yield (sec, e)
        if (decls.length < 2) {
          out.println(s"${hits.length} caller(s) of $name:\n")
          print_caller_rows(out, hits, loci, loc_w, flags)
        }
        else {
          /* Declared more than once: group the sites by the declarations each
             can see, so two unrelated `sim_tape`s are not one list
             [callee-attribution].  A group is a SET of positions in `decls`,
             and a position, not an `Entry`, is the identity: `Entry` is a case
             class, and two field-equal declarations in two same-named theories
             (p9probe's three `shared`s) are still two declarations. */
          val vis = new Reach.Visibility(sections, flags.reach)
          val groups = mutable.LinkedHashMap.empty[List[Int], mutable.ListBuffer[Int]]
          for ((h, k) <- hits.zipWithIndex)
            groups.getOrElseUpdate(vis.visible_indices(decls, h._1.theory),
              new mutable.ListBuffer[Int]) += k
          val hit_at = hits.toVector
          val locus_at = loci.toVector
          val decl_at = decls.toVector
          def decl(i: Int): String = {
            val (sec, e) = decl_at(i)
            s"(${e.tag}) $EM_DASH ${thy(sec)} [L${e.thy_line}]"
          }
          out.println(s"${hits.length} caller(s) of $name, which has ${decls.length} declarations:")
          import scala.math.Ordering.Implicits.seqOrdering
          for (key <- groups.keys.toList.sortBy(k => (k.length, k))) {
            val ks = groups(key).toList
            /* A corpus name can be in reach many times over (`mono`, 40+), so
               the list is capped; the rows below still say where each site is. */
            val shown = key.take(3).map(decl).mkString("; ")
            val more = if (key.length > 3) s"; +${key.length - 3} more" else ""
            val which =
              if (key.length == 1) s"$name ${decl(key.head)}"
              else s"$name, any of ${key.length}: $shown$more"
            out.println(s"\n$which: ${ks.length} caller(s)\n")
            print_caller_rows(out, ks.map(hit_at), ks.map(locus_at), loc_w, flags)
          }
        }
      }
    }
  }

  /* The located rows of `callers`, each with its owner and `-U` context.  The
     locus column width is the caller's: a grouped answer aligns every group
     to one column. */
  private def print_caller_rows(out: Out, hits: List[(Theory_Section, Int, String)],
    loci: List[String], loc_w: Int, flags: Flags
  ): Unit = {
    val n_after = 0 max flags.context
    for (((sec, line_no, text), loc) <- hits.zip(loci)) {
      val encl = Commands.enclosing_entry(sec, line_no)
      out.println(s"  ${pad_right(loc, loc_w)}  " +
        s"${Commands.owner_field(encl)}  ${Py.strip(text)}")
      if (n_after > 0) {
        val src = sec.source
        val label = loc.substring(0, loc.lastIndexOf(':'))
        /* The context lines keep ripgrep's `-` marker: it flags the line as
           context rather than a match, and `parse_locus` strips it so the
           locus still round-trips. */
        var off = 1
        while (off <= n_after && line_no - 1 + off < src.length) {
          out.println(s"  $label:${line_no + off}-  ${Py.rstrip(src(line_no - 1 + off))}")
          off += 1
        }
      }
    }
  }

  def cmd_callees(out: Out, err: Out, sections: List[Theory_Section], name0: String,
    flags: Flags, namespace: Namespace.Table = Namespace.census,
    graphs: Usage_Graph.Graph_Cache = new Usage_Graph.Graph_Cache
  ): Unit = {
    var name = name0
    val g =
      graphs(sections, flags.drop_names_upto, reach = flags.reach,
        namespace = namespace)
    if (!g.all_names(name)) {
      Commands.resolve_binding(sections, name) match {
        case Some((parent, how)) =>
          out.println(s"# '$name' is $how $parent; reporting $parent's callees " +
            "(shared proof body).")
          name = parent
        case None =>
          Commands.fail_subject(out, err, s"'$name' is not in the entry index")
      }
    }
    /* Which declaration of each callee a row names: the ones the seed's own
       theories can see, nearest first [callee-attribution]. */
    val resolve = Reach.seen_from(sections, name, flags.reach)
    if (flags.recursive) {
      val reachable =
        Usage_Graph.bfs_depths(n => g.callees.getOrElse(n, Set.empty), List(name)) - name
      render_graph_results(out, sections, reachable, "dependency", name, flags, resolve)
    }
    else {
      val used0 = g.callees.getOrElse(name, Set.empty)
      val used =
        if (flags.external) {
          /* Mirror of `callers --external`: drop callees defined in NAME's own
             theory, leaving only its cross-theory dependencies.  A callee is
             local when a declaration it RESOLVES to is: a name declared both
             here and in an import is this theory's own when the seed sees its
             own [callee-attribution]. */
          val own_theory = Usage_Graph.entry_by_name(sections).get(name).map(_._1)
          used0.filter(u => resolve(u).forall(d => !own_theory.contains(d._1.theory)))
        }
        else used0
      if (flags.mode == "count") out.println(used.size.toString)
      else if (used.isEmpty) {
        val scope = if (flags.external) "cross-theory " else ""
        out.println(s"No ${scope}references found in $name's body.")
      }
      else {
        out.println(s"${used.size} callee(s) of $name:\n")
        val labels = Render.locus_labels(sections)
        /* One row per declaration the seed can see: a name declared twice is
           attributed to the one in reach, never by load order. */
        for (uname <- used.toList.sorted)
          resolve(uname) match {
            case Nil => out.println(s"  $uname")
            case ds =>
              for ((sec, e) <- ds)
                out.println(s"  $uname (${e.tag}) $EM_DASH " +
                  s"${labels.getOrElse(sec.path, sec.theory)} [L${e.thy_line}]")
          }
      }
    }
  }


  /* ------------------------------------------------------------------ */
  /* methods                                                            */
  /* ------------------------------------------------------------------ */

  /* Proof-method usage, the complement of the citation graph.

       methods        ranked tally of every proof method used, with occurrence
                      counts and corpus share.
       methods NAME   every live use of NAME with its location and owning
                      entry — the method analogue of `callers`. */
  def cmd_methods(out: Out, err: Out, sections: List[Theory_Section],
    name: Option[String], flags: Flags,
    namespace: Namespace.Table = Namespace.census
  ): Unit = {
    val (counts, located) = Usage_Graph.scan_methods(sections, name)
    val count_map = counts.toMap

    name match {
      case None =>
        if (flags.mode == "count") out.println(counts.length.toString)  // distinct methods
        else if (counts.isEmpty) out.println("No proof-method uses found.")
        else {
          val ranked = counts.sortBy(-_._2)      // stable: ties keep first-seen order
          if (flags.mode == "names") for ((meth, _) <- ranked) out.println(meth)
          else {
            val total = counts.map(_._2).sum
            val shown = if (flags.mode == "all") ranked else ranked.take(30)
            val suffix = if (flags.mode == "all") "" else s" (top ${shown.length})"
            out.println(s"${counts.length} proof methods used across $total " +
              s"by/apply/proof introducers$suffix:\n")
            val name_w = shown.map(_._1.length).max
            for ((meth, c) <- shown)
              out.println(s"  ${pad_right(meth, name_w)}  ${pad_left(c.toString, 8)}  " +
                s"${pad_left(Py.format_fixed(100.0 * c / total, 1), 5)}%")
            if (flags.mode != "all" && ranked.length > shown.length)
              out.println(s"\n  ... ${ranked.length - shown.length} more methods " +
                "(use -a for all, or `methods NAME` for uses)")
          }
        }

      case Some(m) =>
        /* Two authorities, and both are needed.  `counts` says the project uses
           NAME in introducer position, which includes tactics no fixed table can
           carry — an entry's own Eisbach / ML method.  Gating on the table alone
           refused to locate exactly the methods the tally had just reported.  The
           table is still consulted, for the opposite case: a genuine method this
           project happens not to use should answer "no uses", not "not a method".
           Failing both is the only real error, and it must stay one — a mistyped
           name would otherwise get an empty success for a question never asked. */
        if (!count_map.contains(m) && !namespace.methods(m))
          Commands.fail_subject(out, err,
            s"'$m' is not used as a proof method here, and is not in the " +
              "resolved proof-method namespace.  Try `methods` for the list of " +
              "methods actually used.")
        else if (flags.mode == "count") out.println(located.length.toString)
        else if (located.isEmpty) out.println(s"No uses of method '$m' found.")
        else {
          val labels = Render.locus_labels(sections)
          val loci =
            located.map(u => s"${Render.theory_locus(labels, u.path)}:${u.line_no}")
          val loc_w = loci.map(_.length).max
          if (flags.mode == "names")
            for ((u, loc) <- located.zip(loci))
              out.println(s"  ${pad_right(loc, loc_w)}  " + Commands.owner_field(u.owner))
          else {
            out.println(s"${located.length} use(s) of method '$m':\n")
            for ((u, loc) <- located.zip(loci))
              out.println(s"  ${pad_right(loc, loc_w)}  " +
                s"${Commands.owner_field(u.owner)}  ${Py.strip(u.text)}")
          }
        }
    }
  }


  /* ------------------------------------------------------------------ */
  /* unused                                                             */
  /* ------------------------------------------------------------------ */

  /* Entries with zero callers.  Names in `keep` are live roots — never flagged,
     for a top-of-pyramid theorem that legitimately has no in-project caller. */
  def compute_unused(g: Usage_Graph.Call_Graph, keep: Set[String]): Set[String] =
    g.all_names.filter(n => !keep(n) && g.callers.getOrElse(n, Set.empty).isEmpty)

  /* Fixed-point cascade: an entry is unused if all its callers are.  Returns
     `{name: depth}` with depth 0 = directly unused, 1 = became unused once the
     depth-0 entries are removed, and so on.

     LEVEL-SYNCHRONISED: a pass tests against the set as it stood BEFORE the
     pass, so a chain does not collapse into one level depending on the order
     names happen to come out of a hash table.  The reference implementation
     tests against the set as it GROWS, which makes its depth labels depend on
     Python's per-process string hash seed — the same corpus prints different
     depths on two consecutive runs (`dev/DIVERGENCES.md`, D10).  The unused SET
     is the same either way; only the labels move. */
  def compute_unused_recursive(g: Usage_Graph.Call_Graph, keep: Set[String]): Map[String, Int] = {
    val unused = mutable.LinkedHashMap.empty[String, Int]
    for (n <- compute_unused(g, keep)) unused(n) = 0
    var depth = 1
    var changed = true
    while (changed) {
      changed = false
      val settled = unused.keySet.toSet
      for (name <- g.all_names if !settled(name) && !keep(name)) {
        val callers = g.callers.getOrElse(name, Set.empty)
        if (callers.nonEmpty && callers.subsetOf(settled)) {
          unused(name) = depth
          changed = true
        }
      }
      depth += 1
    }
    unused.toMap
  }

  /* The forest of unused roots with exclusive subtree sizes: for each root
     (zero callers, modulo `keep`), the entries reachable ONLY from it and the
     whole cone reachable from it.

     A single-pass BFS is INCORRECT here — a node's root-set must accumulate
     from ALL its callers, but a BFS visits each node once at first discovery
     and misses later-discovered contributions.  So: fixed-point iteration,
     which the citation DAG makes converge in O(longest caller chain) passes.
     Kept roots are seeded too, so an entry shared between an unused root and a
     live one is not counted as exclusive to the unused one — it would survive
     a prune. */
  def compute_forest(g: Usage_Graph.Call_Graph, sections: List[Theory_Section],
    keep: Set[String]
  ): List[(String, Int, Int, Int, Int)] = {
    val roots = compute_unused(g, keep)
    val all_roots = roots | keep
    val root_sets = mutable.LinkedHashMap.empty[String, Set[String]]
    for (r <- all_roots) root_sets(r) = Set(r)

    var changed = true
    while (changed) {
      changed = false
      for (name <- g.all_names if !all_roots(name)) {
        var rset = Set.empty[String]
        for (c <- g.callers.getOrElse(name, Set.empty))
          rset = rset | root_sets.getOrElse(c, Set.empty)
        if (rset.nonEmpty && !root_sets.get(name).contains(rset)) {
          root_sets(name) = rset
          changed = true
        }
      }
    }

    val entry_lines = mutable.LinkedHashMap.empty[String, Int]
    for (sec <- sections; e <- sec.entries
         if g.all_names(e.name) && !entry_lines.contains(e.name))
      entry_lines(e.name) = e.line_count

    val result = new mutable.ListBuffer[(String, Int, Int, Int, Int)]
    for (root <- roots.toList.sorted) {
      var ee, el, te, tl = 0
      for ((name, rset) <- root_sets if rset(root)) {
        val sz = entry_lines.getOrElse(name, 0)
        te += 1
        tl += sz
        if (rset.size == 1) { ee += 1; el += sz }
      }
      result += ((root, ee, el, te, tl))
    }
    result.toList.sortBy(-_._3)                 // by exclusive lines, descending
  }

  private def render_forest(out: Out, sections: List[Theory_Section],
    forest: List[(String, Int, Int, Int, Int)], flags: Flags
  ): Unit = {
    if (forest.isEmpty) out.println("No unused roots found.")
    else if (flags.mode == "count") out.println(forest.length.toString)
    else {
      val by_name = Usage_Graph.entry_by_name(sections)
      out.println(s"${forest.length} unused roots:\n")
      out.println(s"  ${pad_right("Root", 42)}  ${pad_left("Excl", 5)}  " +
        s"${pad_left("Lines", 6)}  ${pad_left("Total", 5)}  ${pad_left("Lines", 6)}  Theory")
      out.println(s"  ${pad_right("-" * 42, 42)}  ${pad_left("-" * 5, 5)}  " +
        s"${pad_left("-" * 6, 6)}  ${pad_left("-" * 5, 5)}  ${pad_left("-" * 6, 6)}  ------")
      for ((root, ee, el, te, tl) <- forest) {
        val thy = by_name.get(root).map(_._1).getOrElse("?")
        out.println(s"  ${pad_right(root, 42)}  ${pad_left(ee.toString, 5)}  " +
          s"${pad_left(el.toString, 6)}  ${pad_left(te.toString, 5)}  " +
          s"${pad_left(tl.toString, 6)}  $thy")
      }
    }
  }

  private def render_unused(out: Out, entries: List[(String, Entry, Int)],
    flags: Flags, recursive: Boolean
  ): Unit = {
    val label = if (recursive) "transitively unused" else "unused"
    val total = entries.length
    /* Before the empty guard [count-mode-zero]: a project with nothing unused
       has ZERO unused entries, and that is the answer a script wants — the one
       case it most wants to branch on, and the one that used to be a
       sentence. */
    if (flags.mode == "count") out.println(total.toString)
    else if (entries.isEmpty) out.println("No unused entries found.")
    else if (flags.by_theory) {
      val theory_entries = mutable.LinkedHashMap.empty[String, mutable.ListBuffer[(Entry, Int)]]
      for ((theory, e, depth) <- entries)
        theory_entries.getOrElseUpdate(theory, new mutable.ListBuffer) += ((e, depth))
      val total_lines =
        theory_entries.values.flatten.filter(_._1.thy_line > 0).map(_._1.line_count).sum
      out.println(s"$total $label entries across ${theory_entries.size} theories " +
        s"($total_lines source lines):\n")
      for ((theory, tes) <- theory_entries.toList.sortBy(-_._2.length)) {
        val lines = tes.filter(_._1.thy_line > 0).map(_._1.line_count).sum
        val head = tes.take(4).map(_._1.name).mkString(", ")
        val names = if (tes.length > 4) head + s", ... (+${tes.length - 4})" else head
        out.println(s"  ${pad_left(tes.length.toString, 3)}  ${pad_right(theory, 30)}  " +
          s"${pad_left(lines.toString, 5)} lines  $names")
      }
    }
    else {
      if (recursive) {
        val direct = entries.count(_._3 == 0)
        val cascade = total - direct
        val total_lines = entries.filter(_._2.thy_line > 0).map(_._2.line_count).sum
        out.println(s"$total $label entries ($direct direct + $cascade cascading, " +
          s"$total_lines source lines):\n")
      }
      else out.println(s"$total unused entries (zero callers):\n")
      out.println(s"${pad_right("Tag", 8)}  ${pad_right("Name", 42)}  Theory  (span)")
      out.println(s"${pad_right("-" * 8, 8)}  ${pad_right("-" * 42, 42)}  ------")
      for ((theory, e, depth) <- entries) {
        val mark = if (recursive && depth > 0) s"  [cascade depth $depth]" else ""
        out.println(s"${pad_right(e.tag, 8)}  ${pad_right(e.name, 42)}  $theory  " +
          s"(${e.src_start}..${e.thy_end}, ${e.line_count} lines)$mark")
      }
    }
  }

  def cmd_unused(out: Out, err: Out, sections: List[Theory_Section], flags: Flags,
    namespace: Namespace.Table = Namespace.census,
    graphs: Usage_Graph.Graph_Cache = new Usage_Graph.Graph_Cache
  ): Unit = {
    /* `derived = true` here and NOWHERE else.  The citation graph is over FACTS,
       and `foo_def` is a different fact from `foo` — `callers foo` keeps meaning
       `foo`.  Deadness, though, is a question about the DECLARATION: deleting
       `definition foo` breaks every proof citing `foo_def`, so such a proof keeps
       `foo` alive.  Asking the fact-level question here would report live
       definitions as dead. */
    val g = graphs(sections, flags.drop_names_upto, derived = true,
      reach = flags.reach, namespace = namespace)

    val keep = flags.keep
    if (keep.nonEmpty) {
      val unknown = (keep -- g.all_names).toList.sorted
      if (unknown.nonEmpty) {
        out.flush()
        err.println("warning: --keep names not found in call graph: " + unknown.mkString(", "))
      }
    }

    if (flags.roots) render_forest(out, sections, compute_forest(g, sections, keep), flags)
    else {
      val unused_map =
        if (flags.recursive) compute_unused_recursive(g, keep)
        else compute_unused(g, keep).map(_ -> 0).toMap
      val rows = new mutable.ListBuffer[(String, Entry, Int)]
      for (sec <- sections; e <- sec.entries
           if Usage_Graph.citable_tags(e.tag) && e.name != "?" && unused_map.contains(e.name))
        rows += ((sec.theory, e, unused_map(e.name)))
      render_unused(out, rows.toList, flags, flags.recursive)
    }
  }


  /* `unused --locals`: proof-local names bound and never read
     [unused-locals].  One row per binding — `LOCUS  NAME  KIND  ENTRY` — in
     source order, the locus first so the row's first field pastes back into
     `enclosing` or `lines`; the scan and its caveats are `Proof_Locals`'.
     Widths are counted in code points, as the reference's `format` counts
     them. */
  def cmd_unused_locals(out: Out, sections: List[Theory_Section], flags: Flags,
    windows: Map[java.nio.file.Path, List[Proof_Locals.Window]] = Map.empty
  ): Unit = {
    val rows = Proof_Locals.unread_locals(sections, windows, flags.keep)
    def width(s: String): Int = s.codePointCount(0, s.length)
    def pad(s: String, w: Int): String = s + (" " * ((w - width(s)) max 0))
    if (flags.mode == "count") out.println(rows.length.toString)
    else if (rows.isEmpty) out.println("No unread local names found.")
    else {
      val labels = Render.locus_labels(sections)
      def label(sec: Theory_Section): String = labels.getOrElse(sec.path, sec.theory)
      if (flags.by_theory) {
        /* `Counter.most_common()`: by count, descending, ties in first-seen
           order — a stable sort over insertion order. */
        val counts = mutable.LinkedHashMap.empty[String, Int]
        for ((sec, _) <- rows) {
          val thy = label(sec)
          counts(thy) = counts.getOrElse(thy, 0) + 1
        }
        out.println(s"${rows.length} unread local names across ${counts.size} theories:\n")
        for ((thy, n) <- counts.toList.sortBy(-_._2))
          out.println(s"  ${pad_left(n.toString, 4)}  $thy")
      }
      else {
        val cells = rows.map { case (sec, b) => (s"${label(sec)}:${b.line}", b.name, b.kind, b.entry) }
        val w0 = cells.map(c => width(c._1)).max
        val w1 = cells.map(c => width(c._2)).max
        val w2 = cells.map(c => width(c._3)).max
        for ((locus, name, kind, entry) <- cells)
          out.println(s"${pad(locus, w0)}  ${pad(name, w1)}  ${pad(kind, w2)}  $entry")
      }
    }
  }


  /* ------------------------------------------------------------------ */
  /* graph                                                              */
  /* ------------------------------------------------------------------ */

  /* A DOT-safe double-quoted ID.  Isabelle names routinely carry backslashes
     (`split\<^sub>i_tree`), and DOT reads `\` as an escape introducer inside a
     quoted ID, so an unescaped name is not merely ugly: `\<` would be consumed
     and the graph would carry a different name than the corpus does. */
  private def dot_quote(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  final case class Graph_Data(kind: String, nodes: List[Json.Obj],
    edges: List[(String, String)], external: Set[String]) {
    def json: Json.T =
      Json.Obj(List(
        "kind" -> Json.Str(kind),
        "nodes" -> Json.Arr(nodes),
        "edges" -> Json.Arr(edges.map(e => Json.Arr(List(Json.Str(e._1), Json.Str(e._2)))))))

    def node_names: List[String] =
      nodes.map(_.fields.collectFirst { case ("name", Json.Str(s)) => s }.getOrElse(""))
  }

  /* Nodes = indexed entries; edges = caller -> callee. */
  private def citation_graph_data(sections: List[Theory_Section], flags: Flags,
    namespace: Namespace.Table, graphs: Usage_Graph.Graph_Cache
  ): Graph_Data = {
    val g =
      graphs(sections, flags.drop_names_upto, reach = flags.reach,
        namespace = namespace)
    val by_name = Usage_Graph.entry_by_name(sections)
    val known = g.all_names.toList.sorted.filter(by_name.contains)
    val nodes =
      for (n <- known) yield {
        val (thy, e) = by_name(n)
        Json.Obj(List("name" -> Json.Str(n), "theory" -> Json.Str(thy),
          "tag" -> Json.Str(e.tag), "line" -> Json.Num(e.thy_line)))
      }
    val known_set = known.toSet
    val edges =
      (for {
        (caller, callees) <- g.callees.toList if known_set(caller)
        callee <- callees if known_set(callee)
      } yield (caller, callee)).sorted
    Graph_Data("citation", nodes, edges, Set.empty)
  }

  /* Nodes = theories; edges = importer -> imported.  Out-of-project imports are
     kept as nodes flagged `external`, not dropped: they are a real part of the
     picture a dependency diagram is for, and query knows their raw token even
     though it does not load their sources. */
  private def import_graph_data(sections: List[Theory_Section]): Graph_Data = {
    val by_theory = Usage_Graph.sections_by_theory(sections)
    val nodes = new mutable.ListBuffer[Json.Obj]
    for (s <- sections.sortBy(_.theory))
      nodes += Json.Obj(List("name" -> Json.Str(s.theory), "external" -> Json.Bool(false),
        "lines" -> Json.Num(s.thy_lines), "entries" -> Json.Num(s.entries.length)))
    val edges = new mutable.ListBuffer[(String, String)]
    val external = mutable.LinkedHashSet.empty[String]
    for (sec <- sections; imp <- Discovery.thy_imports(sec.path))
      resolve_import(imp, by_theory) match {
        case None => external += imp; edges += ((sec.theory, imp))
        case Some(r) => edges += ((sec.theory, r))
      }
    for (n <- external.toList.sorted)
      nodes += Json.Obj(List("name" -> Json.Str(n), "external" -> Json.Bool(true)))
    Graph_Data("imports", nodes.toList, edges.toList.distinct.sorted, external.toSet)
  }

  def cmd_graph(out: Out, sections: List[Theory_Section], kind: String, fmt: String,
    flags: Flags, namespace: Namespace.Table = Namespace.census,
    graphs: Usage_Graph.Graph_Cache = new Usage_Graph.Graph_Cache
  ): Unit = {
    val data =
      if (kind == "citation") citation_graph_data(sections, flags, namespace, graphs)
      else import_graph_data(sections)
    if (fmt == "json")
      /* Sorted and indented: the output of two runs over the same tree must
         diff cleanly, which is most of what makes an export worth having. */
      out.println(Json.render(data.json))
    else {
      out.println(s"digraph ${data.kind} {")
      out.println("  rankdir=LR;")
      for (n <- data.node_names) {
        val attrs = if (data.external(n)) " [style=dashed]" else ""
        out.println(s"  ${dot_quote(n)}$attrs;")
      }
      for ((src, dst) <- data.edges) out.println(s"  ${dot_quote(src)} -> ${dot_quote(dst)};")
      out.println("}")
    }
  }
}
