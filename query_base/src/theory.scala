/*  Title:      query_base/src/theory.scala

One theory's parse, and a whole root's parse in parallel.

The order matters and is the same order the reference implementation uses:
the region scan runs FIRST, because one pass feeds three consumers — the
character columns (`live_source`), the whole-noise LINES derived from them (the
line-granular masks), and the declaration scan, which must not read a
commented-out `definition` or an ML `fun` as an entry.  Preambles are attached
before spans, because a preamble fixes an entry's `src_start` and `src_start`
is the boundary the entry ABOVE ends at.
*/

package isabelle.query

import scala.language.unsafeNulls


import isabelle.*

import java.nio.file.{Path => JPath}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.collection.mutable


object Theory {
  /* Bound running parses and scheduled futures, without a barrier behind each
     slow file. Workers claim distinct slots; only a successful join publishes
     the ordered result. This still retains the final corpus, not a heap cap. */
  val parallelism: Int = math.max(1, math.min(4, Runtime.getRuntime.availableProcessors()))

  def map_bounded[A, B](f: A => B, xs: List[A]): List[B] = {
    Exn.Interrupt.expose()
    val input = xs.toVector
    val result = new Array[Any](input.length)
    val next = new AtomicInteger
    val stopped = new AtomicBoolean
    def work(worker: Int): Unit = {
      try {
        var done = false
        while (!done && !stopped.get()) {
          Exn.Interrupt.expose()
          val i = next.getAndIncrement()
          if (i >= input.length) done = true
          else if (!stopped.get()) result(i) = f(input(i))
        }
      }
      catch {
        case exn: Throwable => stopped.set(true); throw exn
      }
    }
    Par_List.map(work, (0 until math.min(parallelism, input.length)).toList)
    Exn.Interrupt.expose()
    result.iterator.map(_.asInstanceOf[B]).toList
  }

  /* Ordinary malformed/unreadable sources remain skippable. Wrapped fatal
     errors and cancellation must not turn into a successful empty parse. */
  private[isabelle] def recoverable(exn: Throwable): Boolean =
    Model.recoverable(exn)

  /* A theory's own `keywords` clause, read by Isabelle's header parser.  Only
     the kinds that introduce a citable fact map to a tag; proof, diagnostic,
     document and load kinds must NOT create an entry. */
  def header_keywords(path: JPath): Map[String, String] =
    try {
      val node = Document.Node.Name(path.toString, theory = Discovery.theory_stem(path))
      val header = Thy_Header.read(node, Scan.char_reader(File.read(Path.explode(path.toString))))
      (for {
        (name, spec) <- header.keywords
        tag <- Entries.kind_family.get(spec.kind)
      } yield name -> tag).toMap
    }
    catch { case exn: Throwable if recoverable(exn) => Map.empty }

  def read(path: JPath): String = File.read(Path.explode(path.toString))

  def parse_one(theory: String, path: JPath, text: String,
    table: Map[String, String] = Map.empty, session: Option[String] = None
  ): Theory_Section = {
    val (lines, starts) = Py.split_lines(text)
    parse_lines(theory, path, text, lines, starts, table, session)
  }

  /* A section built from ALREADY-SPLIT lines — the stdin path, where the
     content never had a file to re-read.  Re-joining with `\n` is exactly what
     the reference implementation's `splitlines()` round trip amounts to: the
     universal-newline read has already normalised the breaks. */
  def parse_source(theory: String, path: JPath, lines: Array[String],
    table: Map[String, String] = Map.empty
  ): Theory_Section = {
    val text = lines.mkString("\n")
    /* The offsets are computed, not re-derived by splitting: a trailing EMPTY
       line survives here and would not survive a round trip through
       `split_lines`, which drops the empty tail a final break leaves — and the
       region scan indexes `starts` by line, so one line of drift is an
       out-of-bounds read rather than a wrong answer. */
    val starts = new Array[Int](lines.length)
    var off = 0
    for (i <- lines.indices) { starts(i) = off; off += lines(i).length + 1 }
    parse_lines(theory, path, text, lines, starts, table, None)
  }

  /* A NON-theory source (a Markdown memo passed to `grep`): no entry grammar,
     no outline, no text blocks.  The Isabelle declaration grammar does not
     apply to prose, and inventing entries for it would put fictional owners in
     the search output. */
  def parse_plain(theory: String, path: JPath, lines: Array[String]): Theory_Section =
    new Theory_Section(theory, path, Nil, lines, Regions.empty_result, is_thy = false)

  private def parse_lines(theory: String, path: JPath, text: String,
    lines: Array[String], starts: Array[Int],
    table: Map[String, String], session: Option[String]
  ): Theory_Section = {
    val regions = Regions.scan(text, lines, starts)
    val nonisar_ranges = Regions.nonisar_ranges(lines, regions.nonisar)
    val outer = Model.blank_all(lines, regions.inner)
    val live = Model.blank_all(lines, regions.nonisar)

    val entries =
      Entries.extract_entries(lines, outer, live, regions.open_at, nonisar_ranges, table)

    val text_blocks = Entries.extract_text_blocks(lines)
    /* Document bodies and ML come first because a heading is only a heading
       when a COMMAND introduces it: both heading scans take these spans as the
       places where one cannot start. */
    val prose = text_blocks ::: nonisar_ranges
    val outline = Entries.extract_sections(lines, prose)
    val heading_spans = Entries.extract_heading_spans(lines, prose)
    val comment_ranges = Entries.extract_comment_ranges(lines)
    val comment_lines = Entries.extract_comment_lines(lines, regions.notes)

    Entries.attach_preambles(entries, lines, text_blocks)
    Entries.compute_spans(entries,
      outline.map(_._3) :::
        Entries.structural_command_lines(lines, comment_ranges ::: nonisar_ranges, outer),
      lines.length)
    Entries.attach_annotations(entries, comment_lines)

    /* Built once for the whole theory, not once per entry: `proof_extent`
       asks it per line, and the ranges it comes from are the same for every
       entry in the file. */
    val noise_mask = Entries.line_mask(lines.length, nonisar_ranges)
    /* Terms AND comments blanked: the block structure `proof_extent` reads
       must not see a `qed` in a comment or a `.` in a term [body-end-text]. */
    val outer_live = Model.blank_all(outer, regions.nonisar)
    /* Each `text` block's body, its first line excluded: that line is where
       the command is recognised. */
    val prose_body = Entries.line_mask(lines.length,
      for ((lo, hi) <- text_blocks if hi > lo) yield (lo + 1, hi))
    for (e <- entries) {
      e.theory = theory
      e.body_end_line =
        if (e.proof_line > 0)
          Entries.proof_extent(lines, e.proof_line, e.thy_end, noise_mask, outer_live, prose_body)
        else if (e.decl_end_line > 0) e.decl_end_line
        else e.thy_line
    }
    Entries.mark_shared_lines(entries)

    new Theory_Section(theory, path, entries, lines, regions,
      outline = outline, text_blocks = text_blocks, heading_spans = heading_spans,
      comment_ranges = comment_ranges, nonisar_ranges = nonisar_ranges,
      session = session)
  }


  /* A whole root, parsed in parallel.

     The custom-command table is a UNION over every discovered header, mirroring
     Isabelle's session-wide `Keywords.++`: a theory that USES `AOT_theorem` is
     parsed correctly even though the command is DECLARED in a different
     theory's header, which a per-file table cannot do.  It is therefore built
     in a first pass, before any body is parsed. */
  final case class Plan(
    found: List[(Discovery.Found, Map[String, String])],
    union: Map[String, String]
  ) {
    def table(own: Map[String, String]): Map[String, String] =
      if (own.isEmpty) union else union ++ own
  }

  def plan(root_dir: JPath): Plan = {
    val owned =
      map_bounded((f: Discovery.Found) =>
        (f, if (f.path.getFileName.toString.endsWith(".thy")) header_keywords(f.path)
            else Map.empty[String, String]),
        Discovery.theories(root_dir))
    Plan(owned, owned.foldLeft(Map.empty[String, String])(_ ++ _._2))
  }

  /* One theory, or nothing if it cannot be read or parsed — a corpus sweep
     must not stop at a single unreadable file. */
  def parse(f: Discovery.Found, table: Map[String, String]): Option[Theory_Section] =
    try Some(parse_one(f.name, f.path, read(f.path), table, f.session))
    catch { case exn: Throwable if recoverable(exn) => None }

  def parse_root(root_dir: JPath): List[Theory_Section] = {
    val p = plan(root_dir)
    map_bounded((fk: (Discovery.Found, Map[String, String])) =>
      parse(fk._1, p.table(fk._2)), p.found).flatten
  }
}
