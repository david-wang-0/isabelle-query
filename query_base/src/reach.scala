/*  Title:      query_base/src/reach.scala

Import reachability: which declarations a citation site could possibly be
about.

A name in an Isabelle proof denotes something the theory can SEE, and a theory
sees exactly its own declarations plus those of its transitive `imports`.  The
scanners above this file work name-first — they find the token `rev` on a line
and ask which indexed entry is called `rev` — so over a corpus that declares one
word many times they attribute a citation to a declaration the citing theory
could not name.  Whole-AFP `callers rev` is the standard case: `List.rev`,
`Sorting_Algorithms.rev`, and a dozen entry-local `rev`s, all reported as uses
of one another.

This is the necessary condition that removes those, and only those:

    a site in theory T may be attributed to a declaration in theory D
    iff  D = T  or  D is in T's transitive import closure.

It is one-directional by construction — it can only DROP an attribution, never
invent one — so a site that still reaches several same-named declarations stays
multi-attributed, and a site whose name the project does not declare at all is
left alone (there is nothing to be visible or invisible).  Position WITHIN a
theory is not consulted: a citation above the declaration it names is still
attributed to it.  That refinement needs a per-line declaration order the
entry index already has, and is deliberately not built here.

Two deliberate approximations, both on the permissive side, because the filter
must never remove an attribution that could be real:

  * an import spelled as a PATH resolves by its leaf name
    (`import_candidates`) — Isabelle's own rule, and since [p10-theory-leaf]
    the same rule that NAMES a theory a ROOT declares by path, so the two ends
    meet at the leaf and neither side needs an alias table.  `deps` / `uses` /
    `graph imports` take the rule through `resolve_import`: a token the
    resolver cannot map is not a missing feature but a HOLE, and a hole
    prunes [import-leaf];
  * the graph is keyed by theory NAME, and where a corpus declares the same
    theory name twice (the AFP has many a `Misc`) the adjacency is the UNION of
    every section of that name.  `Usage.import_depths`, which `deps` / `refs`
    read, takes the last-wins section instead; the two agree except on such a
    duplicate, where this one reaches further.
  * a declaration is any entry or bound name of that spelling, whatever its
    tag.  A `rev` that is a LOCALE in one theory therefore keeps a `rev`
    citation alive there even though the citation graph's node is a lemma.

`--reach name` restores the unfiltered, name-only attribution — the semantics
the Python reference implements, and the mode `dev/difftest.sh` compares in.
It is a VALUE threaded from the CLI (`Flags.reach`) rather than a process
global: there is ONE default (`DEFAULT_MODE`, below) and every front end gets
it, the CLI, the warm server, the jEdit plugin and a direct library caller
alike, with nothing to rebind per request.
*/

package isabelle.query

import scala.language.unsafeNulls


import isabelle.*

import java.nio.file.Files

import scala.collection.mutable


object Reach {
  /* ------------------------------------------------------------------ */
  /* the switch                                                         */
  /* ------------------------------------------------------------------ */

  /* THE one default, and it is a VALUE, not a global.  `closure` scopes
     attribution by what the citing theory can see; `name` matches by name
     alone, which is the compatibility mode and what the Python reference
     implements.

     It travels as `Flags.reach`, from `--reach {closure,name}` on the five
     attributing verbs, and every engine entry point takes it as a parameter
     defaulting to this constant.  So the CLI, the warm server, the jEdit
     plugin and a direct library caller all get the same default with nothing
     to rebind — one process-global fewer than P7c shipped, and the flag rides
     through the server and the thin client verbatim because it is argv.
     (CONTRIBUTING.md, "a configurable global that moves a measurement gets ONE
     default": the default is here, and the one channel is the flag.) */
  val MODES: List[String] = List("closure", "name")
  val DEFAULT_MODE: String = "closure"


  /* ------------------------------------------------------------------ */
  /* import resolution                                                  */
  /* ------------------------------------------------------------------ */

  /* The last path segment of a theory name or an `imports` token — what
     `Thy_Header.import_name` keeps.  `"../BV/Altern"` and `"Altern"` denote
     the same theory to Isabelle, and so must here [import-leaf].

     ONE definition of Isabelle's rule, in `Discovery`, which is also where a
     ROOT-declared theory is named by it [p10-theory-leaf]. */
  def theory_leaf(name: String): String = Discovery.import_name(name)

  /* Every in-project theory an `imports` token could denote, most specific
     spelling first; empty when the token is external.

     `Discovery.thy_imports` returns tokens verbatim, but the section index is
     keyed by theory NAME.  Three spellings reach a loaded theory, tried in
     order:

       * bare, matching directly (`Substrate`);
       * session-qualified, by the tail after the last `.`
         (`Proj_Base.Substrate`);
       * PATH-SPELLED, by its leaf — `imports "../WFair"` in
         `HOL-UNITY`, `imports "variants/a_norreqid/A_Aodv_Loop_Freedom"` in
         AODV, `imports "Nested/Nested_Fix"` from a sibling.  The `.` rule
         alone cannot map the first, because it finds the `.` of `..` and
         yields `/WFair`.

     The third is Isabelle's own rule (`Thy_Header.import_name` takes the last
     segment), and it is the same rule that NAMES a ROOT-declared theory
     (`Discovery.import_name`, D15).  Without it the token is classified
     external — cosmetic for `deps`, but a HOLE in the visibility closure,
     which may only DROP and so deletes every citation across the edge in
     silence: 2,803 over `src/HOL` and 65,745 over the AFP [import-leaf].

     A genuinely external import (`HOL-Library.FuncSet`) names no in-project
     theory by any of the three, so the list is empty and the caller keeps the
     RAW token for the `[out-of-project]` line.  The leaf rule adds no new way
     to mistake one for a local theory: it fires only when the TOKEN contains a
     separator, which an external session-qualified import never does.

     There was a fourth rule until [p10-theory-leaf], and its disappearance is
     a consequence of D15 rather than a change of mind: a `by_leaf` alias table
     mapped a bare `imports Reach` onto a section a ROOT had spelled
     `"Simple/Reach"`.  No loaded name carries a separator any more — every one
     is a file stem or `Discovery.import_name` of a declared string — so that
     table was empty on every corpus, and a rule that cannot fire is worse than
     no rule.  The list therefore has at most one element now; the callers that
     took several are unchanged, because "at most one" is not something to
     encode twice. */
  def import_candidates(imp: String, known: String => Boolean): List[String] =
    if (known(imp)) List(imp)
    else {
      val dot = imp.lastIndexOf('.')
      val tail = if (dot >= 0) imp.substring(dot + 1) else ""
      if (dot >= 0 && known(tail)) List(tail)
      else {
        val leaf0 = theory_leaf(imp)
        val d = leaf0.lastIndexOf('.')
        val leaf = if (d >= 0) leaf0.substring(d + 1) else leaf0
        if (leaf != imp && known(leaf)) List(leaf) else Nil
      }
    }

  /* The one in-project theory an `imports` token denotes, or `None`.

     `import_candidates` narrowed to a single answer for the verbs that print a
     dependency (`deps`, `uses`, `graph imports`), which need one edge per
     import clause rather than a set.

     THE one definition — `Usage.resolve_import` is this function with the
     membership test spelled as a map, because `deps` needs the section too. */
  def resolve_import(imp: String, known: String => Boolean): Option[String] =
    import_candidates(imp, known).headOption


  /* ------------------------------------------------------------------ */
  /* the closure                                                        */
  /* ------------------------------------------------------------------ */

  /* Theories are interned to dense integer ids and each theory's closure is
     ONE `java.util.BitSet` row over them.  The alternative — a `Set[String]`
     per theory — is what the whole-AFP number rules out: 10,262 theories at an
     average closure of a few hundred names is hundreds of megabytes of boxed
     strings, against 10,262 x 10,262 bits = 13 MB here, flat and independent of
     how deep the import chains run. */
  final class Closure private[Reach] (
    private val ids: Map[String, Int],
    private val rows: Array[java.util.BitSet],
    private val unreadable: java.util.BitSet,
    private val child: Array[Array[Int]]
  ) {
    def theories: Int = rows.length

    /* -1 for a theory this closure does not know, which is how an unknown
       theory ends up constraining nothing. */
    def id(theory: String): Int = ids.getOrElse(theory, -1)

    /* AN UNREADABLE HEADER MEANS "UNKNOWN", NEVER "IMPORTS NOTHING".
       `Discovery.thy_imports` answers `Nil` both for a theory that imports
       nothing and for a file it cannot read, and through it the two are the
       same answer — which they must not be.  A section parsed from a BUFFER
       (the plugin hands the engine one for an unsaved file) would otherwise
       silently lose every cross-theory edge it has.  For a rule justified by
       "it can only drop", degrading to "sees nothing" is the one direction
       that breaks the justification, so a walk that met an unreadable header
       anywhere declines to filter at all.  Transitive, because the walk is:
       the row already holds everything reachable, so one BitSet intersection
       answers it. */
    private def unknown(i: Int): Boolean = rows(i).intersects(unreadable)

    /* What a site in `theory` may be attributed to.  An UNKNOWN theory admits
       everything: the filter may only remove an attribution it can positively
       rule out, and about a theory it has never seen it can rule out nothing. */
    def visible_from(theory: String): Int => Boolean = {
      val i = id(theory)
      if (i < 0 || unknown(i)) (_ => true)
      else {
        val row = rows(i)
        (j: Int) => j >= 0 && row.get(j)
      }
    }

    def visible(from: String, to: String): Boolean = visible_from(from)(id(to))

    /* Is `theory`'s closure unknown -- a theory this closure has never seen,
       or one whose walk meets an unreadable header?  The rules that only DROP
       ask this first and decline to drop when it holds. */
    def unknown_theory(theory: String): Boolean = {
      val i = id(theory)
      i < 0 || unknown(i)
    }

    /* `theory` at 0 and each transitive in-project import at its SHORTEST
       import depth, indexed by theory id (-1 = not in the closure); None when
       the closure is unknown.  The rows above are sets, and "nearest first"
       [callee-attribution] needs the distance, so this walks the same
       adjacency breadth-first.  Computed on demand and never stored here: the
       closure is shared by every request of a resident host, so a memo
       belongs to the request that asked (`Visibility`). */
    def depths(theory: String): Option[Array[Int]] =
      if (unknown_theory(theory)) None
      else {
        val d = Array.fill(rows.length)(-1)
        val queue = new mutable.ArrayDeque[Int]
        val start = id(theory)
        d(start) = 0
        queue += start
        while (queue.nonEmpty) {
          val v = queue.removeHead()
          for (c <- child(v) if d(c) < 0) { d(c) = d(v) + 1; queue += c }
        }
        Some(d)
      }

    /* Total closure size, for the memory / cost note in dev/P7C-STATUS.md. */
    def total_edges: Long = rows.foldLeft(0L)(_ + _.cardinality())
  }

  private def build(sections: List[Theory_Section]): Closure = {
    val ids = mutable.LinkedHashMap.empty[String, Int]
    for (sec <- sections) if (!ids.contains(sec.theory)) ids(sec.theory) = ids.size
    val id_map = ids.toMap
    val n = ids.size

    /* THE LEAF RULE'S OTHER HALF, retired.  A ROOT may declare a theory by
       path — `theories "Nested/Nested_Fix"` — and until [p10-theory-leaf] this
       engine carried it under that spelling, so a sibling's
       `imports "../Nested/Nested_Fix"` resolved to a leaf no known name
       matched: a hole, and a hole prunes silently (`codeqs quad` answered 2
       where the source has 3).  A `by_leaf` alias table closed it from the
       theory end.  Since D15 the theory IS `Nested_Fix`, so the import's own
       leaf rule reaches it and the table was empty on every corpus; it is
       gone, and `dev/p7cprobe.sh` §8b is the fixture that says so.

       The closure still takes EVERY candidate `import_candidates` offers
       rather than the first: it may only WIDEN, and a closure that is too
       large is merely weak where one that is too small deletes real
       citations. */

    /* One file read and one header parse per section, and over the whole AFP
       there are ten thousand of them — the only part of this that touches the
       disk, so it is the only part worth parallelising.  The READABILITY test
       has to happen here, beside the read: `Discovery.thy_imports` answers
       `Nil` for a file it cannot open, so downstream "imports nothing" and
       "cannot be read" are indistinguishable, and they mean opposite things to
       a filter that may only drop (`Closure.unknown`). */
    val headers = Par_List.map(
      (sec: Theory_Section) =>
        (Files.isRegularFile(sec.path), Discovery.thy_imports(sec.path)),
      sections)

    /* Per THEORY NAME, not per section, and any unreadable section poisons the
       name: the adjacency is the union of every section of that name, so a
       union missing one section's imports is a closure that is too SMALL. */
    val unreadable = new java.util.BitSet(n)
    val kids = Array.fill(n)(mutable.LinkedHashSet.empty[Int])
    for ((sec, (readable, imps)) <- sections.zip(headers)) {
      val src = id_map(sec.theory)
      if (!readable) unreadable.set(src)
      for (imp <- imps; name <- import_candidates(imp, id_map.contains)) {
        val dst = id_map(name)
        if (dst != src) kids(src) += dst
      }
    }
    val child = Array.tabulate(n)(i => kids(i).toArray)

    /* reach(v) = {v} + the union of reach over v's imports, by ITERATIVE
       post-order DFS: the recursion depth is the import chain, and AFP entries
       run hundreds deep. */
    val rows = Array.fill(n)(new java.util.BitSet(n))
    val state = new Array[Byte](n)              // 0 unseen, 1 on the stack, 2 done
    val node = new Array[Int](n + 1)
    val next = new Array[Int](n + 1)
    var cyclic = false
    var root = 0
    while (root < n) {
      if (state(root) == 0) {
        var sp = 0
        node(0) = root
        next(0) = 0
        state(root) = 1
        while (sp >= 0) {
          val v = node(sp)
          val k = next(sp)
          if (k < child(v).length) {
            next(sp) = k + 1
            val c = child(v)(k)
            if (state(c) == 0) { sp += 1; node(sp) = c; next(sp) = 0; state(c) = 1 }
            else if (state(c) == 1) cyclic = true
          }
          else {
            val row = rows(v)
            row.set(v)
            for (c <- child(v)) row.or(rows(c))
            state(v) = 2
            sp -= 1
          }
        }
      }
      root += 1
    }

    /* A cycle in an `imports` graph is not a legal Isabelle project, but a
       half-written one is a real thing to be handed, and there the DFS folds in
       a row that was still being built.  Under-approximating would PRUNE, so
       the one case that could is repaired by fixed point rather than left. */
    if (cyclic) {
      var changed = true
      while (changed) {
        changed = false
        var v = 0
        while (v < n) {
          val row = rows(v)
          val before = row.cardinality()
          for (c <- child(v)) row.or(rows(c))
          if (row.cardinality() != before) changed = true
          v += 1
        }
      }
    }

    new Closure(id_map, rows, unreadable, child)
  }

  /* Cached per corpus, keyed by the IDENTITY of the section list: one load of a
     project produces one list, and the warm server and the plugin both hold
     theirs for the life of the index, so every verb of a session shares one
     closure.  Four slots let several resident projects alternate without
     rebuilding their closures; least-recently used is evicted first.

     The keys are WEAK — a stale entry must not pin a re-indexed corpus's
     sources in memory, which for the plugin is the whole difference between a
     cache and a leak.  The values contain only the derived graph, never the
     section list.  Dead keys are removed on the next access; until then their
     values may remain retained, but there are never more than four of them. */
  private val CACHE_CAPACITY = 4

  private final case class Cache_Entry(
    key: java.lang.ref.WeakReference[AnyRef],
    value: Closure
  )

  /* Oldest first, most recently used last.  A four-element linear walk keeps
     the identity comparison explicit and avoids teaching a structural map
     about weak identity keys.  Every mutation is under `Reach`'s monitor. */
  private val cache = new mutable.ArrayBuffer[Cache_Entry](CACHE_CAPACITY)

  private def clean_cache(): Unit = {
    var i = cache.length - 1
    while (i >= 0) {
      if (cache(i).key.get == null) cache.remove(i)
      i -= 1
    }
  }

  def closure(sections: List[Theory_Section]): Closure = synchronized {
    val key = sections.asInstanceOf[AnyRef]
    clean_cache()

    var found = -1
    var i = 0
    while (found < 0 && i < cache.length) {
      if (cache(i).key.get eq key) found = i
      i += 1
    }

    if (found >= 0) {
      val entry = cache.remove(found)
      cache += entry
      entry.value
    }
    else {
      val value = build(sections)
      cache += Cache_Entry(new java.lang.ref.WeakReference(key), value)
      if (cache.length > CACHE_CAPACITY) cache.remove(0)
      value
    }
  }

  /* Development / probe hook: drop the whole memo so a measurement of the
     closure cost measures the closure and not a hit. */
  def clear_cache(): Unit = synchronized { cache.clear() }

  /* Development / probe hook: how many closures the memo holds, so a test can
     pin that a request built exactly one -- or, for a name the project
     declares nowhere, none (`site_filter`'s cheap path). */
  def cached_closures: Int = synchronized { clean_cache(); cache.length }


  /* ------------------------------------------------------------------ */
  /* the filters                                                        */
  /* ------------------------------------------------------------------ */

  /* Every theory that declares `name`, as an entry or as a name one binds — a
     datatype constructor, a `shows` conjunct.  A bound name is a real
     declaration of that spelling, and `codeqs Cons` is precisely the verb that
     asks about one. */
  def declaring_theories(sections: List[Theory_Section], name: String): List[String] = {
    val out = new mutable.ListBuffer[String]
    for (sec <- sections)
      if (sec.entries.exists(e => e.name == name || e.bindings.exists(_._1 == name)) &&
        !out.contains(sec.theory)) out += sec.theory
    out.toList
  }

  /* Which theories a single-name scan (`callers`, `instances`, `codeqs`) may
     report a hit in.  Everything under `--reach name` — and equally when the
     project declares the name NOWHERE: `callers` answers for any token, and a
     token this project does not declare is a mention of something external,
     which no import closure has an opinion about.

     The undeclared case is tested FIRST, before the closure is asked for, and
     that ordering is the difference between a cheap verb and an expensive one:
     building the closure reads every theory header in the corpus, and
     `callers <some token>` — the plugin's commonest call, on whatever word is
     under the caret — is exactly the case that needs none of it. */
  def site_filter(sections: List[Theory_Section], name: String,
    reach: String = DEFAULT_MODE
  ): String => Boolean =
    if (reach != "closure") (_ => true)
    else {
      val theories = declaring_theories(sections, name)
      if (theories.isEmpty) (_ => true)
      else {
        val c = closure(sections)
        val declared = theories.map(c.id).filter(_ >= 0)
        if (declared.isEmpty) (_ => true)
        else
          (theory: String) => {
            val visible = c.visible_from(theory)
            declared.exists(visible)
          }
      }
    }


  /* ------------------------------------------------------------------ */
  /* which declaration a row names                                      */
  /* ------------------------------------------------------------------ */

  type Declarations = List[(Theory_Section, Entry)]

  /* The call graph is keyed by NAME, so a kept edge says only that SOME
     declaration of the callee is visible from the citing theory; a row that
     then names one has to ask again which [callee-attribution].  Until 0.9.8
     every row named the first declaration in load order, which for a name
     declared twice could be one the citer cannot see.

     A VALUE per request, not process state [p10-namespace-value]: the depth
     memo lives exactly as long as the resolver that asked for it, and the
     closure underneath is the shared, immutable one.  Under `--reach name`
     the closure is never built. */
  final class Visibility(sections: List[Theory_Section], mode: String) {
    private lazy val c: Closure = closure(sections)
    private val memo = mutable.HashMap.empty[String, Option[Array[Int]]]

    private def depths(theory: String): Option[Array[Int]] =
      memo.getOrElseUpdate(theory, c.depths(theory))

    /* The declarations in `decls` a site in one of `theories` can name,
       nearest by import depth first, ties in load order.  Every visible one,
       not a pick: two visible theories declaring one name is a collision the
       index cannot resolve, and naming one would be a guess.  All of `decls`
       under `--reach name`, when any of the closures is unknown, or when none
       is visible (the edge was kept on an unknown closure) -- the rule may
       only drop where it is confident.  A declaration's theory is looked up
       by NAME, as the closure is built: two same-named theories are both
       visible or both not. */
    def visible(decls: Declarations, theories: Iterable[String]): Declarations =
      if (mode != "closure") decls
      else {
        val arr = decls.toArray
        val best = new Array[Int](arr.length)
        java.util.Arrays.fill(best, -1)
        val it = theories.iterator
        var unknown = false
        while (!unknown && it.hasNext) {
          depths(it.next()) match {
            case None => unknown = true
            case Some(d) =>
              for (i <- arr.indices) {
                val j = c.id(arr(i)._1.theory)
                if (j >= 0 && d(j) >= 0 && (best(i) < 0 || d(j) < best(i))) best(i) = d(j)
              }
          }
        }
        val seen = arr.indices.filter(best(_) >= 0)
        if (unknown || seen.isEmpty) decls
        else seen.sortBy(i => (best(i), i)).map(arr(_)).toList
      }

    /* The positions in `decls` a site in `theory` can name: `visible`'s
       answer as a SET (in load order), for the grouping of `callers NAME`,
       where only membership matters.  Asked once per hit, so it reads the
       closure's bit row instead of walking depths. */
    def visible_indices(decls: Declarations, theory: String): List[Int] = {
      lazy val all = decls.indices.toList
      if (mode != "closure" || c.unknown_theory(theory)) all
      else {
        val sees = c.visible_from(theory)
        val kept = decls.iterator.zipWithIndex
          .collect { case ((sec, _), i) if sees(c.id(sec.theory)) => i }.toList
        if (kept.isEmpty) all else kept
      }
    }

    /* Can some theory of `targets` be reached from `theory`?  None when
       `theory`'s closure is unknown. */
    def reaches_any(theory: String, targets: Iterable[String]): Option[Boolean] =
      if (c.unknown_theory(theory)) None
      else {
        val sees = c.visible_from(theory)
        Some(targets.exists(t => sees(c.id(t))))
      }
  }

  /* `callees` (plain and `-r`): each name's declarations that `seed`'s own
     theories can see, nearest first [callee-attribution].  The seed's homes
     are the theories of ALL its declarations, so a seed declared in two
     theories resolves from both, at its nearest.  It holds at every depth of
     `callees -r`: an import closure is transitive, so whatever a callee's
     theory can see, the seed's theory can see as well. */
  def seen_from(sections: List[Theory_Section], seed: String, mode: String
  ): String => Declarations = {
    val decls = Usage_Graph.declarations_by_name(sections)
    val vis = new Visibility(sections, mode)
    val home = decls.getOrElse(seed, Nil).map(_._1.theory).distinct
    n => vis.visible(decls.getOrElse(n, Nil), home)
  }

  /* `callers -r`: each name's declarations whose theory can see SOME
     declaration of `seed` -- the reverse direction of `seen_from`
     [callee-attribution].  Necessary, not sufficient: a caller at any depth
     cites its way down to the seed, so its theory's closure holds one of the
     seed's, and a declaration that fails that cannot be the caller.  Only a
     name declared more than once is asked at all; every declaration under
     `--reach name`, when a closure is unknown, or when none passes.  Kept
     rows stay in load order. */
  def seeing(sections: List[Theory_Section], seed: String, mode: String
  ): String => Declarations = {
    val decls = Usage_Graph.declarations_by_name(sections)
    val vis = new Visibility(sections, mode)
    val targets = decls.getOrElse(seed, Nil).map(_._1.theory).distinct
    n => {
      val ds = decls.getOrElse(n, Nil)
      if (mode != "closure" || ds.length < 2) ds
      else {
        val answers = ds.map { case d @ (sec, _) => (d, vis.reaches_any(sec.theory, targets)) }
        if (answers.exists(_._2.isEmpty)) ds
        else {
          val kept = answers.collect { case (d, Some(true)) => d }
          if (kept.isEmpty) ds else kept
        }
      }
    }
  }
}
