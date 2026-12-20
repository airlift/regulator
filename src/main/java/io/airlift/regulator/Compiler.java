/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.regulator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.LongUnaryOperator;

import static java.util.Objects.requireNonNull;

final class Compiler
{
    private Compiler() {}

    enum CompileStage
    {
        RAW,
        OPTIMIZED,
        FLATTENED,
        BYTEMAP,
    }

    enum Dialect
    {
        RE2,
        TRINO,
        // RE2's program for the Rust frontend, flattened to keep the crate's priority on loops
        // over a body that can match the empty string (see repeatUnbounded).
        RUST,
        // RE2's program for the Java frontend, except for repetitions of a body that can match
        // the empty string, which follow the JDK's loop rule (see repeatUnbounded,
        // javaCountedLoop, and Simplifier's JAVA_FULL mode).
        JAVA,
    }

    private static final int RUNES_SELF = 0x80;
    private static final int UTF_MAX = 4;
    // No budget compiles a program of more instructions than this before flattening.
    static final int MAX_INSTRUCTIONS = 1 << 24;
    // What a required budget is when no budget compiles the program.
    static final long NO_BUDGET = -1;
    // What a required budget is when no bound is proven: every budget holds it.
    static final long UNKNOWN_BUDGET = 0;
    // The instructions a forward program holds beside its expression's: FAIL, MATCH, and the
    // leading loop of an unanchored search.
    static final int PROGRAM_INSTRUCTIONS = 4;
    // The heap a program holds whatever its size, measured with JOL at the program's largest
    // without compressed references, which hold the most: the program object and its atomic
    // fields, the 256-entry bytemap, the word array's least capacity of 16 words, and, while
    // flattening, the 256 hint colors, the first block of emitted words and the block directory,
    // and the scratch objects and their array headers. A program of three instructions peaks at
    // 2,944 bytes while flattening, 2,728 past the per-instruction charge below, against 2,472
    // with compressed references. The program object and its atomic fields take 568 of those
    // bytes, so a field that grows them grows this too. A compiled program keeps less, as the
    // scratch, the hint colors and the blocks go once it is flattened.
    static final int PROGRAM_OVERHEAD_BYTES = 2728;
    private static final int DEFAULT_DFA_MEMORY = 1 << 20;
    // The heap a program holds per instruction until it is flattened. The compiler writes each
    // instruction as one packed word and keeps no instruction object, so references do not count:
    // - 24: the instruction's word. The word array grows by doubling, and while it grows the old
    //   array and the new one, twice its size, are both held: 24 bytes for each instruction then
    //   in the program.
    // - 48: the flattening pass's scratch, which lives beside the program: the reachable set's
    //   two ints, the work stack's int, the root map's three ints, the predecessor lists' first
    //   edge, which the root index map borrows once the lists are done, and, for up to two edges
    //   per instruction, an id and a next link in arrays sized to the edge count. The last 4
    //   bytes cover the unused part of the last flattened instruction block.
    //   Before flattening, the same bytes hold the Trino and Java nullable-loop workspace, which
    //   lives beside a growth of the word array and which compilation drops before flattening:
    //   the clone table's three ints and the walk set's two ints for each of two states, at most
    //   42 bytes as both grow by half.
    // While flattening emits its lists, the word array holds at most 16 bytes per instruction, so
    // the charge leaves 8 beside the scratch for the blocks that hold each emitted word. A program
    // that flattens to more instructions than it compiles to is charged the 49 bytes below for
    // each. Emitting holds 64 bytes per unflattened instruction, its word and the scratch, and 8
    // per emitted word in the blocks, so the 49 bytes cover it once the program flattens to at
    // least 64/41 (about 1.56) times as many. Between the two, constructed grow-on-flatten shapes
    // peaked at up to 0.959 of the share.
    // Flattening drops the unflattened words and the scratch before it builds what the program
    // keeps; see Prog.flatten.
    static final int UNFLATTENED_INSTRUCTION_BYTES = 24 + (8 + 4 + 12 + 4 + 16 + 4);
    // The heap a flattened program retains per instruction, plus the block slot flattening emits
    // it into:
    // - 16: the instruction's word in the program's array, which flattening sizes exactly, and in
    //   the block that held it while flattening emitted it. The blocks' headers and their
    //   directory add well under a byte per instruction, which the 33 bytes of tables below
    //   cover, as flattening finishes before those are built. The root map, an int per
    //   unflattened instruction, is held beside them until then, which either charge covers.
    // - 2: the instruction's output list id, which BitState indexes its visited set by.
    // - 31: the no-submatch NFA tables, which the first no-submatch NFA search builds and the
    //   program keeps: one byte, seven ints and two booleans.
    static final int FLATTENED_INSTRUCTION_BYTES = 16 + 2 + 31;
    private static final int DOMINATOR_ELISION_MINIMUM_INSTRUCTIONS = 1024;
    private static final int DOMINATOR_ELISION_MAXIMUM_VISITS = 1_000_000;
    // Bounds a nullable loop's walk of its body after the first byte, which nested loops repeat
    // for the bodies inside them, at this many states per state before the first byte; past it,
    // the loop clones its whole prefix.
    private static final int NULLABLE_LOOP_WALK_STATES_PER_PREFIX_STATE = 32;

    static Prog compile(Regexp regexp)
    {
        requireNonNull(regexp, "regexp is null");
        return compile(regexp, false, 0);
    }

    /// Compile a Regexp to a Prog, optionally in reverse mode for backward searching.
    ///
    /// **Reverse Mode (`reversed=true`):**
    /// When compiling in reverse mode, two transformations occur:
    /// 1. **Scan Direction:** Resulting program scans bytes right-to-left instead of left-to-right
    /// 2. **Anchor Swapping:** Start/end anchor flags are swapped:
    ///    - Pattern `^abc` compiles to `program.anchorEnd=true, anchorStart=false`
    ///    - Pattern `abc$` compiles to `program.anchorStart=true, anchorEnd=false`
    ///
    /// This makes anchors semantically correct when scanning backward. For example, `^`
    /// (begin-text) becomes the end anchor in a reversed program because when scanning right-to-left,
    /// the "beginning" of the text is reached at the end of the backward scan.
    ///
    /// In a two-pass search, search the original context over `[start, end)`. On success,
    /// the forward boundary is relative to `start`. Anchor the reverse longest-match search
    /// over `[start, start + forwardBoundary)` in the same context.
    ///
    /// See `REVERSE_DFA.md` for boundary examples and failure results.
    ///
    /// @param regexp the parsed regexp to compile
    /// @param reversed if true, compile for reverse (right-to-left) search
    /// @param maxMemory memory budget in bytes (0 = unlimited)
    /// @return compiled Prog
    /// @throws RegexpCompileMemoryLimitException if memory budget is insufficient
    /// @throws RegexpCompileException if compilation fails for a non-memory reason
    static Prog compile(Regexp regexp, boolean reversed, long maxMemory)
    {
        return compile(regexp, reversed, maxMemory, false, Dialect.RE2, CaseFolding.RE2, ByteFrequencies.uniform(), false);
    }

    static Prog compileNormalized(Regexp regexp, boolean reversed, long maxMemory)
    {
        return compile(regexp, reversed, maxMemory, true, Dialect.RE2, CaseFolding.RE2, ByteFrequencies.uniform(), false);
    }

    /// Compiles `regexp`, which [Simplifier#simplify(Regexp,CaseFolding,Compiler.Dialect,long)] has
    /// simplified for `dialect`. Only the Java dialect's simplification keeps REPEAT nodes, and
    /// only the Java dialect compiles them.
    static Prog compileNormalized(Regexp regexp, boolean reversed, long maxMemory, Dialect dialect, CaseFolding caseFolding)
    {
        return compile(regexp, reversed, maxMemory, true, dialect, caseFolding, ByteFrequencies.uniform(), false);
    }

    /// Compiles `regexp` as [#compileNormalized(Regexp,boolean,long,Dialect,CaseFolding)] does,
    /// with `emptyAssertionsStayOnCharacterBoundaries` asking for the rule
    /// [Prog#emptyAssertionsStayOnCharacterBoundaries()] describes. The program takes the rule
    /// when it is UTF-8, compiles no `\C`, and holds one of the assertions the rule changes.
    static Prog compileNormalized(Regexp regexp, boolean reversed, long maxMemory, Dialect dialect, CaseFolding caseFolding, boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        return compile(regexp, reversed, maxMemory, true, dialect, caseFolding, ByteFrequencies.uniform(), emptyAssertionsStayOnCharacterBoundaries);
    }

    /// Compiles `regexp` as
    /// [#compileNormalized(Regexp,boolean,long,Dialect,CaseFolding,boolean)] does, with
    /// `byteFrequencies` choosing the probe byte of a forward program's literal prefix scan.
    static Prog compileNormalized(
            Regexp regexp,
            boolean reversed,
            long maxMemory,
            Dialect dialect,
            CaseFolding caseFolding,
            ByteFrequencies byteFrequencies,
            boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        return compile(regexp, reversed, maxMemory, true, dialect, caseFolding, byteFrequencies, emptyAssertionsStayOnCharacterBoundaries);
    }

    static long estimatedProgramMemory(Prog program)
    {
        return flattenedProgramMemory(program.size()) + program.onePassMemory() + program.prefixScanMemory();
    }

    /// Returns the least budget whose instruction limit holds `instructionCount` instructions
    /// before flattening.
    static long unflattenedProgramMemory(long instructionCount)
    {
        return PROGRAM_OVERHEAD_BYTES + (instructionCount * UNFLATTENED_INSTRUCTION_BYTES);
    }

    /// Returns the least budget whose flatten charge holds `instructionCount` flattened
    /// instructions.
    static long flattenedProgramMemory(long instructionCount)
    {
        return PROGRAM_OVERHEAD_BYTES + (instructionCount * FLATTENED_INSTRUCTION_BYTES);
    }

    /// Throws [RegexpCompileMemoryLimitException] when the program's charged memory exceeds a
    /// positive `maxMemory`, reporting that charge as the budget the program needs. A long
    /// prefix's shift table is configured after flattening and comes out of what the flatten
    /// charge left, so it can need more than remains.
    static void requireProgramFits(Prog program, long maxMemory)
    {
        if (maxMemory <= 0) {
            return;
        }
        long programMemory = estimatedProgramMemory(program);
        if (programMemory > maxMemory) {
            throw new RegexpCompileMemoryLimitException(maxMemory, programMemory);
        }
    }

    /// Returns the exception for a program that needs more than `maxInstructions`, the
    /// instruction limit of a positive `maxMemory` (see [#maxUnflattenedInstructions(long)]),
    /// before flattening. It reports the budget for one more instruction as a lower bound, or no
    /// budget once the limit is [#MAX_INSTRUCTIONS].
    static RegexpCompileMemoryLimitException instructionLimitExceeded(long maxMemory, long maxInstructions)
    {
        if (maxInstructions >= MAX_INSTRUCTIONS) {
            return RegexpCompileMemoryLimitException.fitsNoBudget(maxMemory);
        }
        return new RegexpCompileMemoryLimitException(maxMemory, unflattenedProgramMemory(Math.max(maxInstructions, 0) + 1));
    }

    /// Returns a lower bound on the least budget with which [#compileNormalized] compiles the
    /// forward program of `regexp` after simplifying it in `dialect`, [#NO_BUDGET] where no
    /// budget compiles it, or [#UNKNOWN_BUDGET] where the expression's instructions are not
    /// counted. `rejection` is that compile's failure when it was given
    /// `programMemory` of a rejected budget, and `budgetForProgramMemory` turns program memory
    /// into the least budget that gives it. The bound is the larger of what the failed check
    /// measured it needs and the budget whose instruction limit holds the expression's least
    /// instruction count (see [Simplifier#estimateInstructions]). No budget compiles a program
    /// past [#MAX_INSTRUCTIONS] instructions, or one the check found larger than the largest
    /// flattened program.
    static long requiredProgramBudget(
            RegexpCompileMemoryLimitException rejection,
            long programMemory,
            LongUnaryOperator budgetForProgramMemory,
            Regexp regexp,
            CaseFolding caseFolding,
            Dialect dialect)
    {
        Optional<Simplifier.EstimatedInstructions> counted = Simplifier.estimateInstructions(regexp, caseFolding, dialect, MAX_INSTRUCTIONS);
        if (counted.isEmpty()) {
            return UNKNOWN_BUDGET;
        }
        Simplifier.EstimatedInstructions estimate = counted.orElseThrow();
        // FAIL and MATCH, and the leading loop of a search the expression does not anchor.
        long programInstructions = estimate.mayAnchorStart() ? PROGRAM_INSTRUCTIONS - 2 : PROGRAM_INSTRUCTIONS;
        return requiredBudget(rejection, programMemory, budgetForProgramMemory, estimate.count() + programInstructions);
    }

    /// Returns a lower bound on the least budget with which [#compileSet] compiles `regexp`, the
    /// alternation of a set's patterns, unanchored where `unanchored`, [#NO_BUDGET] where no
    /// budget compiles it, or [#UNKNOWN_BUDGET] where its instructions are not counted.
    /// `rejection` is its failure with `maxMemory`; the bound is found as
    /// [#requiredProgramBudget] finds a program's.
    static long requiredSetBudget(RegexpCompileMemoryLimitException rejection, long maxMemory, Regexp regexp, boolean unanchored)
    {
        Optional<Simplifier.EstimatedInstructions> counted = Simplifier.estimateInstructions(regexp, CaseFolding.RE2, Dialect.RE2, MAX_INSTRUCTIONS);
        if (counted.isEmpty()) {
            return UNKNOWN_BUDGET;
        }
        // FAIL, and the leading loop of an unanchored set; each pattern's match is its own.
        return requiredBudget(rejection, maxMemory, LongUnaryOperator.identity(), counted.orElseThrow().count() + (unanchored ? 3 : 1));
    }

    /// Returns the exception a compile with `maxMemory` throws for `rejection`, reporting
    /// `requiredBudget`, a lower bound on the least budget the pattern compiles with by any
    /// route, or that no budget compiles it where it is [#NO_BUDGET]. A bound the rejected budget
    /// already holds proves nothing, so it is left out. The exception keeps the rejection's stack
    /// trace, which shows the check that failed.
    static RegexpCompileMemoryLimitException withRequiredBudget(RegexpCompileMemoryLimitException rejection, long maxMemory, long requiredBudget)
    {
        RegexpCompileMemoryLimitException result;
        if (requiredBudget == NO_BUDGET) {
            result = RegexpCompileMemoryLimitException.fitsNoBudget(maxMemory);
        }
        else if (requiredBudget > maxMemory) {
            result = new RegexpCompileMemoryLimitException(maxMemory, requiredBudget);
        }
        else {
            result = new RegexpCompileMemoryLimitException(maxMemory);
        }
        result.setStackTrace(rejection.getStackTrace());
        return result;
    }

    private static long requiredBudget(RegexpCompileMemoryLimitException rejection, long programMemory, LongUnaryOperator budgetForProgramMemory, long instructions)
    {
        RegexpCompileMemoryLimitException measured = rejection.measured();
        if (measured.fitsNoBudget() || instructions > MAX_INSTRUCTIONS) {
            return NO_BUDGET;
        }
        long requiredProgramMemory = unflattenedProgramMemory(instructions);
        if (measured.hasRequiredMaxMemory()) {
            // The check may have been given less than the program's memory, by an amount the
            // budget does not change.
            requiredProgramMemory = Math.max(requiredProgramMemory, programMemory + (measured.requiredMaxMemory() - measured.maxMemoryBytes()));
        }
        return budgetForProgramMemory.applyAsLong(requiredProgramMemory);
    }

    /// Returns how many instructions a forward program compiled without a budget emits for
    /// `leaf`, a node without children, or the unbudgeted instruction limit where it emits more.
    /// The rune cache is cleared for each class, so a class emits as many instructions alone as
    /// in any expression.
    static long leafInstructions(Regexp leaf, CaseFolding caseFolding, boolean latin1)
    {
        CompilerState compiler = new CompilerState(caseFolding);
        compiler.setup(leaf.parseFlags() | (latin1 ? Regexp.LATIN1 : 0), 0, Dialect.RE2);
        int initialSize = compiler.program.size();
        try {
            compiler.compileNode(leaf, null, 0, 0);
        }
        catch (RegexpCompileMemoryLimitException ignored) {
            // The leaf alone passes the unbudgeted limit, which then counts it.
            return compiler.maxInstructions;
        }
        return (long) compiler.program.size() - initialSize;
    }

    /// Returns how many instructions a program compiled with a positive `maxMemory` may hold
    /// before it is flattened. It is not positive when `maxMemory` cannot hold the program's
    /// overhead and one instruction. For a count from 1 through [#MAX_INSTRUCTIONS],
    /// [#unflattenedProgramMemory(long)] is the least budget that allows it.
    static long maxUnflattenedInstructions(long maxMemory)
    {
        return Math.min(MAX_INSTRUCTIONS, (maxMemory - PROGRAM_OVERHEAD_BYTES) / UNFLATTENED_INSTRUCTION_BYTES);
    }

    /// Returns how many instructions a program compiled with `maxMemory` may hold once it is
    /// flattened.
    static int maxFlattenedInstructions(long maxMemory)
    {
        if (maxMemory <= 0) {
            return Prog.MAX_FLATTENED_INSTRUCTIONS;
        }
        return (int) Math.min(Prog.MAX_FLATTENED_INSTRUCTIONS, (maxMemory - PROGRAM_OVERHEAD_BYTES) / FLATTENED_INSTRUCTION_BYTES);
    }

    /// Returns where the rune cache puts `keys`, rune-suffix keys inserted in order.
    static SeededHash.Placement runeCachePlacementForTesting(long[] keys)
    {
        CompilerState.RuneCache cache = new CompilerState.RuneCache();
        for (int index = 0; index < keys.length; index++) {
            cache.put(keys[index], index + 1);
        }
        return cache.placement();
    }

    private static Prog compile(
            Regexp regexp,
            boolean reversed,
            long maxMemory,
            boolean normalized,
            Dialect dialect,
            CaseFolding caseFolding,
            ByteFrequencies byteFrequencies,
            boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        Prog program = compileInternal(
                regexp,
                reversed,
                maxMemory,
                CompileStage.BYTEMAP,
                true,
                normalized,
                dialect,
                caseFolding,
                byteFrequencies,
                emptyAssertionsStayOnCharacterBoundaries);
        if (!reversed) {
            program.prepareOnePass();
        }
        return program;
    }

    /// Compiles an RE2 set. `emptyAssertionsStayOnCharacterBoundaries` asks for the rule
    /// [Prog#emptyAssertionsStayOnCharacterBoundaries()] describes, which the set's program takes
    /// as [#compileNormalized(Regexp,boolean,long,Dialect,CaseFolding,boolean)] describes; a
    /// compiled `\C` in any pattern of the set keeps it off the whole program, while a `\C` that
    /// simplifies away, as in `é\B\C{0}`, does not.
    static Prog compileSet(Regexp regexp, boolean unanchored, boolean anchorBoth, long maxMemory, boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        return compileSet(regexp, unanchored, anchorBoth, maxMemory, Dialect.RE2, CaseFolding.RE2, true, emptyAssertionsStayOnCharacterBoundaries);
    }

    /// Compiles a set as [#compileSet(Regexp,boolean,boolean,long,boolean)] does for a caller
    /// that drops the program when it does not fit, so a rejection does not keep what it would
    /// need to measure the budget the program needs.
    static Prog compileOptionalSet(
            Regexp regexp,
            boolean unanchored,
            boolean anchorBoth,
            long maxMemory,
            Dialect dialect,
            CaseFolding caseFolding,
            boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        return compileSet(regexp, unanchored, anchorBoth, maxMemory, dialect, caseFolding, false, emptyAssertionsStayOnCharacterBoundaries);
    }

    private static Prog compileSet(
            Regexp regexp,
            boolean unanchored,
            boolean anchorBoth,
            long maxMemory,
            Dialect dialect,
            CaseFolding caseFolding,
            boolean measuresRejection,
            boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        requireNonNull(regexp, "regexp is null");
        CompilerState compiler = new CompilerState(caseFolding);
        compiler.setup(regexp.parseFlags(), maxMemory, dialect);
        compiler.setAnchorBoth = anchorBoth;
        compiler.measuresRejection = measuresRejection;
        compiler.runsOnePass = false;

        Regexp simplifiedRegexp = Simplifier.simplify(regexp, caseFolding, dialect, maxMemory);
        Fragment compiledFragment = compiler.compileTree(simplifiedRegexp, 2 * compiler.maxInstructions);
        compiler.program.setHasLoop(compiler.compiledLoop);

        compiler.program.setAnchorStart(true);
        compiler.program.setAnchorEnd(true);
        if (unanchored) {
            compiledFragment = compiler.concatenate(compiler.dotStar(), compiledFragment);
        }
        compiler.program.setCanMatchEmpty(compiledFragment.nullable);
        compiler.program.setStart(compiledFragment.begin);
        compiler.program.setStartUnanchored(compiledFragment.begin);
        compiler.recordCharacterBoundaryRule(emptyAssertionsStayOnCharacterBoundaries);
        return compiler.finish(CompileStage.BYTEMAP);
    }

    static Prog compileForBenchmark(Regexp regexp, boolean reversed, long maxMemory, CompileStage stage)
    {
        // Benchmark-only hook to isolate Compiler pipeline stages.
        return compileInternal(regexp, reversed, maxMemory, stage, false, false, Dialect.RE2, CaseFolding.RE2, ByteFrequencies.uniform(), false);
    }

    static Prog compileNormalizedForBenchmark(Regexp regexp, boolean reversed, long maxMemory, CompileStage stage)
    {
        return compileNormalizedForBenchmark(regexp, reversed, maxMemory, stage, Dialect.RE2, CaseFolding.RE2);
    }

    static Prog compileNormalizedForBenchmark(Regexp regexp, boolean reversed, long maxMemory, CompileStage stage, Dialect dialect, CaseFolding caseFolding)
    {
        // Benchmark-only hook to isolate stages after AST normalization.
        return compileInternal(regexp, reversed, maxMemory, stage, false, true, dialect, caseFolding, ByteFrequencies.uniform(), false);
    }

    private static Prog compileInternal(
            Regexp regexp,
            boolean reversed,
            long maxMemory,
            CompileStage stage,
            boolean configureForwardMetadata,
            boolean normalized,
            Dialect dialect,
            CaseFolding caseFolding,
            ByteFrequencies byteFrequencies,
            boolean emptyAssertionsStayOnCharacterBoundaries)
    {
        requireNonNull(regexp, "regexp is null");
        requireNonNull(stage, "stage is null");
        CompilerState compiler = new CompilerState(caseFolding);
        compiler.setup(regexp.parseFlags(), maxMemory, dialect);
        compiler.reversed = reversed;

        // Match upstream compile.cc: compiler runs Regexp::Simplify() first,
        // primarily to eliminate counted repetitions (and later to expand named classes).
        Regexp simplifiedRegexp = normalized ? regexp : Simplifier.simplify(regexp, caseFolding, dialect, maxMemory);

        // Match upstream compile.cc: record whether the compiled program is anchored by
        // BeginText/EndText ops and remove those anchors from the AST for optimization.
        // This is conservative and has a small recursion depth bound.
        AnchorStripResult startStrip = stripAnchorStart(simplifiedRegexp, 0);
        simplifiedRegexp = startStrip.regexp();
        boolean isAnchorStart = startStrip.anchored();

        AnchorStripResult endStrip = stripAnchorEnd(simplifiedRegexp, 0);
        simplifiedRegexp = endStrip.regexp();
        boolean isAnchorEnd = endStrip.anchored();

        // Generate fragment for entire regexp.
        Fragment compiledFragment = compiler.compileTree(simplifiedRegexp, 2 * compiler.maxInstructions);
        boolean canMatchEmpty = compiledFragment.nullable;
        compiler.program.setHasLoop(compiler.compiledLoop);

        // Success: append Match at end and record start.
        compiler.reversed = false;
        compiledFragment = compiler.concatenate(compiledFragment, compiler.match(0));

        compiler.program.setReversed(reversed);

        // Apply anchor flags, SWAPPING them for reversed programs.
        // This makes anchors work correctly when searching backward:
        // - "^abc" in reverse: match must end at text beginning (anchorEnd=true)
        // - "abc$" in reverse: match must start at text end (anchorStart=true)
        if (compiler.program.reversed()) {
            compiler.program.setAnchorStart(isAnchorEnd);  // Swap: end becomes start
            compiler.program.setAnchorEnd(isAnchorStart);  // Swap: start becomes end
        }
        else {
            compiler.program.setAnchorStart(isAnchorStart);
            compiler.program.setAnchorEnd(isAnchorEnd);
            compiler.program.setFinalTerminatorEndAssertion(finalTerminatorEndAssertion(simplifiedRegexp, 0));
        }

        compiler.program.setStart(compiledFragment.begin);
        if (!compiler.program.anchorStart()) {
            // Unanchored entry: prepend .*? loop.
            compiledFragment = compiler.concatenate(compiler.dotStar(), compiledFragment);
        }
        compiler.program.setStartUnanchored(compiledFragment.begin);
        compiler.program.setCanMatchEmpty(canMatchEmpty);
        compiler.recordCharacterBoundaryRule(emptyAssertionsStayOnCharacterBoundaries);
        compiler.skipDominatorPass = stage.ordinal() >= CompileStage.FLATTENED.ordinal() &&
                shouldSkipDominatorPass(simplifiedRegexp, reversed, compiler.program.size());

        Prog compiledProgram;
        try {
            compiledProgram = compiler.finish(stage);
        }
        catch (RegexpCompileMemoryLimitException e) {
            // A long prefix's shift table comes out of what the flatten charge leaves, and its
            // size is known before flattening, so a budget the flattened program fits must also
            // hold it.
            if (configureForwardMetadata && !reversed) {
                throw e.addToMeasurement(() -> {
                    Regexp.RequiredPrefixForAccelResult requiredPrefixForAccel = regexp.requiredPrefixForAccel(caseFolding);
                    return requiredPrefixForAccel == null ? 0 : Prog.prefixShiftsMemory(requiredPrefixForAccel.prefix(), requiredPrefixForAccel.foldCase());
                });
            }
            throw e;
        }

        // Match upstream: configure prefix acceleration on forward programs.
        if (configureForwardMetadata && !reversed) {
            Regexp.RequiredPrefixForAccelResult requiredPrefixForAccel = regexp.requiredPrefixForAccel(caseFolding);
            Regexp.FoldedRun foldedRun = requiredPrefixForAccel == null || requiredPrefixForAccel.foldCase()
                    ? foldedRunForAccel(regexp, requiredPrefixForAccel, caseFolding, byteFrequencies)
                    : null;
            if (foldedRun != null) {
                boolean addsPrefixScan = requiredPrefixForAccel == null || requiredPrefixForAccel.prefix().length() == 0;
                compiledProgram.configureFoldCasePrefixRun(foldedRun.bytes(), foldedRun.minimumLead(), foldedRun.maximumLead(), addsPrefixScan, byteFrequencies);
                requireProgramFits(compiledProgram, maxMemory);
            }
            else if (requiredPrefixForAccel != null) {
                compiledProgram.configurePrefixAccel(requiredPrefixForAccel.prefix(), requiredPrefixForAccel.foldCase(), byteFrequencies);
                requireProgramFits(compiledProgram, maxMemory);
            }

            // Configure required prefix for instant rejection.
            // Pattern must be "^literal..." for this optimization.
            Regexp.RequiredPrefixResult requiredPrefix = regexp.requiredPrefix(caseFolding);
            if (requiredPrefix != null) {
                compiledProgram.configureRequiredPrefix(requiredPrefix.prefix(), requiredPrefix.foldCase());
            }

            compiledProgram.setMatchesAnyByteString(matchesAnyByteString(regexp));
        }

        return compiledProgram;
    }

    /// Returns the folded run the prefix scan searches for in place of a folded prefix, or
    /// `null` to keep the prefix. With no prefix, or an empty one, which scans for nothing, the
    /// run with the rarest probe pair is chosen, earliest on ties, unless every match starts with
    /// it and the preferred vectors have 64 lanes, which leave such runs to the DFA's start
    /// bytes. A folded prefix yields only to a run with a rarer pair behind a lead of
    /// varying width, so a pattern whose folds stay in ASCII keeps its prefix.
    private static Regexp.FoldedRun foldedRunForAccel(Regexp regexp, Regexp.RequiredPrefixForAccelResult foldedPrefix, CaseFolding caseFolding, ByteFrequencies byteFrequencies)
    {
        List<Regexp.FoldedRun> runs = regexp.foldedRunsForAccel(caseFolding, byteFrequencies);
        if (runs.isEmpty()) {
            return null;
        }
        ByteFrequencies pairFrequencies = byteFrequencies.forFoldedPairs();
        byte[] prefix = foldedPrefix == null ? new byte[0] : foldedPrefix.prefix().getBytes();
        double bestProbability = Double.POSITIVE_INFINITY;
        if (prefix.length > 0) {
            int size = Math.min(prefix.length, Prog.MAX_FOLD_CASE_PREFIX_BYTES);
            bestProbability = pairFrequencies.foldedProbePairProbability(prefix, pairFrequencies.foldedProbePair(prefix, size));
        }
        Regexp.FoldedRun best = null;
        for (Regexp.FoldedRun run : runs) {
            if (prefix.length > 0 && run.minimumLead() == run.maximumLead()) {
                continue;
            }
            double probability = pairFrequencies.foldedProbePairProbability(run.bytes(), pairFrequencies.foldedProbePair(run.bytes(), run.bytes().length));
            if (probability < bestProbability) {
                best = run;
                bestProbability = probability;
            }
        }
        // A run that every match starts with, with no folded prefix, is left out with 64-byte
        // vectors, as with AVX-512 on r8i, and the DFA keeps its start-byte route. There, with
        // JDK 25, the run took 1.23x main's time for Trino's count of (?i)Holmes and 1.52x and
        // 1.59x for (?i)this and (?i)think over 595 KB of English, and 3.68x and 3.81x for
        // (?i)class and (?i)process over 8 MiB of CPython source. Keeping the start-byte route
        // returned all of them to 0.99x to 1.01x, and gave up the run's wins for (?i)works (0.73x)
        // and (?i)watson (0.95x), which return to main's time. On r9g's 16-byte vectors, measured
        // on one host, the same runs took 0.10x to 0.70x main's time, and 1.04x for (?i)this and
        // (?i)think, so narrower vectors keep the run; 32-byte vectors, as with AVX2 or 256-bit
        // SVE, were not measured. The (?i)this and (?i)class figures were measured before
        // a three-byte run needed to be led by a rare letter; their runs thi and cla are led by
        // common letters, so they now get no run. "Folded Prefix Candidate Scan" in
        // REGULATOR_DECISIONS.md explains the width cutoff.
        // VectorSupport is checked first because preferredByteLanes loads the Vector API.
        if (best != null && prefix.length == 0 && best.maximumLead() == 0 &&
                VectorSupport.isAvailable() && VectorSupport.preferredByteLanes() >= 64) {
            return null;
        }
        return best;
    }

    static boolean shouldSkipDominatorPass(Regexp regexp, boolean reversed, int instructionCount)
    {
        return instructionCount >= DOMINATOR_ELISION_MINIMUM_INSTRUCTIONS &&
                DominatorElisionAnalysis.canSkipDominatorPass(regexp, reversed);
    }

    /// Detects patterns that match every possible byte sequence, such as `\C*`.
    ///
    /// UTF-8 `(?s).*` is deliberately excluded because it rejects invalid UTF-8.
    private static boolean matchesAnyByteString(Regexp regexp)
    {
        if (regexp.op() != RegexpOp.STAR) {
            return false;
        }
        Regexp operand = regexp.child(0);
        return operand.op() == RegexpOp.ANY_BYTE ||
                (operand.op() == RegexpOp.ANY_CHAR && (operand.parseFlags() & Regexp.LATIN1) != 0);
    }

    // These checks mirror compile.cc IsAnchorStart/IsAnchorEnd so anchors can be removed
    // without changing the language accepted by the compiled program.
    // Conservative detection (bounded recursion depth) that also removes the anchor ops
    // by rewriting them to empty literal strings (str{}), which compile as nops.
    private record AnchorStripResult(boolean anchored, Regexp regexp) {}

    private static AnchorStripResult stripAnchorStart(Regexp regexp, int depth)
    {
        if (regexp == null || depth >= 4) {
            return new AnchorStripResult(false, regexp);
        }

        return switch (regexp.op()) {
            case CONCAT -> {
                if (regexp.childCount() == 0) {
                    yield new AnchorStripResult(false, regexp);
                }
                AnchorStripResult strippedFirstChild = stripAnchorStart(regexp.child(0), depth + 1);
                if (!strippedFirstChild.anchored()) {
                    yield new AnchorStripResult(false, regexp);
                }
                ArrayList<Regexp> updatedChildren = new ArrayList<>(regexp.childCount());
                updatedChildren.add(strippedFirstChild.regexp());
                for (int childIndex = 1; childIndex < regexp.childCount(); childIndex++) {
                    updatedChildren.add(regexp.child(childIndex));
                }
                yield new AnchorStripResult(true, Regexp.concat(regexp.parseFlags(), updatedChildren));
            }
            case CAPTURE -> {
                AnchorStripResult strippedCaptureChild = stripAnchorStart(regexp.child(0), depth + 1);
                if (!strippedCaptureChild.anchored()) {
                    yield new AnchorStripResult(false, regexp);
                }
                yield new AnchorStripResult(true, Regexp.capture(regexp.parseFlags(), strippedCaptureChild.regexp(), regexp.captureIndex(), regexp.name()));
            }
            case BEGIN_TEXT -> new AnchorStripResult(true, Regexp.literalString(regexp.parseFlags(), new int[0]));
            default -> new AnchorStripResult(false, regexp);
        };
    }

    private static AnchorStripResult stripAnchorEnd(Regexp regexp, int depth)
    {
        if (regexp == null || depth >= 4) {
            return new AnchorStripResult(false, regexp);
        }

        return switch (regexp.op()) {
            case CONCAT -> {
                if (regexp.childCount() == 0) {
                    yield new AnchorStripResult(false, regexp);
                }
                int lastChildIndex = regexp.childCount() - 1;
                AnchorStripResult strippedLastChild = stripAnchorEnd(regexp.child(lastChildIndex), depth + 1);
                if (!strippedLastChild.anchored()) {
                    yield new AnchorStripResult(false, regexp);
                }
                ArrayList<Regexp> updatedChildren = new ArrayList<>(regexp.childCount());
                for (int childIndex = 0; childIndex < lastChildIndex; childIndex++) {
                    updatedChildren.add(regexp.child(childIndex));
                }
                updatedChildren.add(strippedLastChild.regexp());
                yield new AnchorStripResult(true, Regexp.concat(regexp.parseFlags(), updatedChildren));
            }
            case CAPTURE -> {
                AnchorStripResult strippedCaptureChild = stripAnchorEnd(regexp.child(0), depth + 1);
                if (!strippedCaptureChild.anchored()) {
                    yield new AnchorStripResult(false, regexp);
                }
                yield new AnchorStripResult(true, Regexp.capture(regexp.parseFlags(), strippedCaptureChild.regexp(), regexp.captureIndex(), regexp.name()));
            }
            case END_TEXT -> (regexp.parseFlags() & (Regexp.FINAL_LINE_END | Regexp.JAVA_FINAL_END)) == 0
                    ? new AnchorStripResult(true, Regexp.literalString(regexp.parseFlags(), new int[0]))
                    : new AnchorStripResult(false, regexp);
            default -> new AnchorStripResult(false, regexp);
        };
    }

    // Finds a trailing final-terminator assertion through CONCAT and CAPTURE, using
    // stripAnchorEnd's depth limit: Java's $ and \Z, or Trino's $ or Java's under UNIX_LINES,
    // which stripAnchorEnd keeps. Returns its EmptyOp bit, or 0.
    private static int finalTerminatorEndAssertion(Regexp regexp, int depth)
    {
        if (depth >= 4) {
            return 0;
        }
        return switch (regexp.op()) {
            case CONCAT -> regexp.childCount() == 0 ? 0 : finalTerminatorEndAssertion(regexp.child(regexp.childCount() - 1), depth + 1);
            case CAPTURE -> finalTerminatorEndAssertion(regexp.child(0), depth + 1);
            case END_TEXT -> {
                if ((regexp.parseFlags() & Regexp.JAVA_FINAL_END) != 0) {
                    yield EmptyOp.EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR;
                }
                yield (regexp.parseFlags() & Regexp.FINAL_LINE_END) != 0 ? EmptyOp.EMPTY_END_TEXT_OR_FINAL_NEWLINE : 0;
            }
            default -> 0;
        };
    }

    private static final class DominatorElisionAnalysis
    {
        private DominatorElisionAnalysis() {}

        private static boolean canSkipDominatorPass(Regexp regexp, boolean reversed)
        {
            if (regexp.childCount() == 0) {
                return false;
            }

            Regexp[] regexpStack = new Regexp[32];
            int[] nextChildStack = new int[32];
            boolean[] nullableStack = new boolean[32];
            boolean[] hasAlternationStack = new boolean[32];

            int depth = 0;
            int visits = 1;
            regexpStack[0] = regexp;
            if (!initialize(regexp, nullableStack, hasAlternationStack, 0)) {
                return false;
            }

            while (true) {
                Regexp current = regexpStack[depth];
                int childIndex = nextChildStack[depth];
                if (childIndex < current.childCount()) {
                    if (++visits > DOMINATOR_ELISION_MAXIMUM_VISITS) {
                        return false;
                    }
                    nextChildStack[depth] = childIndex + 1;
                    depth++;
                    if (depth == regexpStack.length) {
                        int newSize = regexpStack.length * 2;
                        regexpStack = Arrays.copyOf(regexpStack, newSize);
                        nextChildStack = Arrays.copyOf(nextChildStack, newSize);
                        nullableStack = Arrays.copyOf(nullableStack, newSize);
                        hasAlternationStack = Arrays.copyOf(hasAlternationStack, newSize);
                    }

                    Regexp child = current.child(childIndex);
                    regexpStack[depth] = child;
                    nextChildStack[depth] = 0;
                    if (!initialize(child, nullableStack, hasAlternationStack, depth)) {
                        return false;
                    }
                    continue;
                }

                boolean nullable = nullableStack[depth];
                boolean hasAlternation = hasAlternationStack[depth];
                regexpStack[depth] = null;
                if (depth == 0) {
                    return !nullable && hasAlternation;
                }

                depth--;
                Regexp parent = regexpStack[depth];
                hasAlternationStack[depth] |= hasAlternation;
                switch (parent.op()) {
                    case ALTERNATE -> nullableStack[depth] |= nullable;
                    case CONCAT -> {
                        int completedChild = nextChildStack[depth] - 1;
                        int terminalChild = reversed ? 0 : parent.childCount() - 1;
                        if (nullable && completedChild != terminalChild) {
                            return false;
                        }
                        nullableStack[depth] &= nullable;
                    }
                    default -> throw new IllegalStateException("unexpected parent operation: " + parent.op());
                }
            }
        }

        private static boolean initialize(
                Regexp regexp,
                boolean[] nullableStack,
                boolean[] hasAlternationStack,
                int depth)
        {
            hasAlternationStack[depth] = false;
            switch (regexp.op()) {
                case NO_MATCH, LITERAL, CHAR_CLASS -> nullableStack[depth] = false;
                case EMPTY_MATCH -> nullableStack[depth] = true;
                case LITERAL_STRING -> nullableStack[depth] = regexp.runes().length == 0;
                case ALTERNATE -> {
                    if (regexp.childCount() == 0) {
                        return false;
                    }
                    nullableStack[depth] = false;
                    hasAlternationStack[depth] = true;
                }
                case CONCAT -> {
                    if (regexp.childCount() == 0) {
                        return false;
                    }
                    nullableStack[depth] = true;
                }
                default -> {
                    return false;
                }
            }

            return (regexp.op() != RegexpOp.LITERAL && regexp.op() != RegexpOp.LITERAL_STRING) ||
                    (regexp.parseFlags() & (Regexp.FOLD_CASE | Regexp.FULL_CASE_FOLD)) == 0;
        }
    }

    private enum Encoding
    {
        UTF8,
        LATIN1,
    }

    /// Receives the pieces that [#splitUtf8Range] splits a rune range into. The compiler
    /// turns each piece into byte ranges; a scan plan reads characters by the same pieces.
    interface Utf8RangePieces
    {
        /// Adds every rune from U+0080 through U+10FFFF. The compiler's byte ranges for this piece
        /// accept a lead byte `C2`-`DF`, `E0`-`EF`, or `F0`-`F4`
        /// followed by one, two, or three continuation bytes, so they also accept overlong three-
        /// and four-byte forms, encoded surrogates, and values above U+10FFFF (see
        /// [Utf8#re2CharacterWidth]).
        void addAllNonAscii();

        /// Adds the ASCII runes `low` through `high`, folded when `foldCase`.
        void addAscii(int low, int high, boolean foldCase);

        /// Adds the runes encoded from `low` through `high`, two encodings of one
        /// length. Each position holds one inclusive byte range, from the byte of `low` at
        /// that position through the byte of `high`, and the sequences whose every byte lies
        /// in its position's range are exactly the UTF-8 encodings of those runes.
        void addEncodedRange(byte[] low, byte[] high);
    }

    /// Splits the runes `low` through `high` as `compile.cc AddRuneRangeUTF8`
    /// does, into the pieces its byte ranges come from. Only a range that is exactly U+0080 through
    /// U+10FFFF, alone or after its ASCII part, becomes the lenient
    /// [Utf8RangePieces#addAllNonAscii] piece; every other non-ASCII rune is added as exact
    /// encodings.
    static void splitUtf8Range(int low, int high, boolean foldCase, Utf8RangePieces pieces)
    {
        if (low > high) {
            return;
        }

        // Pick off 80-10FFFF as a common special case.
        if (low == 0x80 && high == Regexp.RUNEMAX) {
            pieces.addAllNonAscii();
            return;
        }

        // Split range into same-length sized ranges.
        for (int i = 1; i < UTF_MAX; i++) {
            int max = maxRune(i);
            if (low <= max && max < high) {
                splitUtf8Range(low, max, foldCase, pieces);
                splitUtf8Range(max + 1, high, foldCase, pieces);
                return;
            }
        }

        // ASCII range is always a special case.
        if (high < RUNES_SELF) {
            pieces.addAscii(low, high, foldCase);
            return;
        }

        // Split range into sections that agree on leading bytes.
        for (int i = 1; i < UTF_MAX; i++) {
            int mask = (1 << (6 * i)) - 1;  // last i bytes of a UTF-8 sequence
            if ((low & ~mask) != (high & ~mask)) {
                if ((low & mask) != 0) {
                    splitUtf8Range(low, low | mask, foldCase, pieces);
                    splitUtf8Range((low | mask) + 1, high, foldCase, pieces);
                    return;
                }
                if ((high & mask) != mask) {
                    splitUtf8Range(low, (high & ~mask) - 1, foldCase, pieces);
                    splitUtf8Range(high & ~mask, high, foldCase, pieces);
                    return;
                }
            }
        }

        // Encode the bounds and emit the piece.
        byte[] encodedLow = encodeUtf8(low);
        byte[] encodedHigh = encodeUtf8(high);
        if (encodedLow.length != encodedHigh.length) {
            throw new RegexpCompileException("invalid UTF-8 rune range split");
        }
        pieces.addEncodedRange(encodedLow, encodedHigh);
    }

    /// Returns whether `range` holds every non-ASCII rune, U+0080 through U+10FFFF. [#splitUtf8Range]
    /// gives such a range the lenient [Utf8RangePieces#addAllNonAscii] piece, so its byte ranges
    /// also accept the malformed sequences that piece describes; any other range accepts exactly the
    /// encodings of its non-ASCII runes.
    static boolean holdsAllNonAscii(RuneRange range)
    {
        return range.low() <= 0x80 && range.high() == Regexp.RUNEMAX;
    }

    private static int maxRune(int length)
    {
        // Maximum rune encoded by a UTF-8 sequence of the specified length.
        int bits;
        if (length == 1) {
            bits = 7;
        }
        else {
            bits = 8 - (length + 1) + 6 * (length - 1);
        }
        return (1 << bits) - 1;
    }

    private static byte[] encodeUtf8(int rune)
    {
        if (rune < 0 || rune > Regexp.RUNEMAX) {
            throw new RegexpCompileException("invalid rune: " + rune);
        }
        byte[] bytes = new byte[Utf8.encodedLength(rune)];
        Utf8.encode(bytes, 0, rune);
        return bytes;
    }

    private static final class CompilerState
            implements Utf8RangePieces
    {
        final Prog program = new Prog();
        // Rune-range compilation state shared while building one program.
        private final RuneCache runeCache = new RuneCache();
        private final Fragment runeRange = new Fragment();
        private final CaseFolding caseFolding;
        // Trino and Java nullable loops share one clone table and one walk set, each grown by
        // half, so their allocation stays proportional to the program however many loops the
        // pattern has, and they fit the scratch an unflattened instruction is charged for.
        private SparseIntArray nullableLoopClones;
        private SparseSet nullableLoopWalk;
        // Whether the pattern compiled a repetition loop. An unanchored search's leading loop is
        // not the pattern's, and does not count.
        private boolean compiledLoop;
        // Whether the pattern compiled an any-byte match, such as RE2's \C or Rust's non-Unicode
        // dot with newline matching enabled, (?s-u:.), which can consume a byte inside a
        // character.
        private boolean compiledAnyByte;

        boolean reversed;
        boolean setAnchorBoth;
        boolean skipDominatorPass;
        // Whether a flattened program that does not fit measures, when asked, what it needs. A
        // caller that drops such a program has no use for the measurement.
        boolean measuresRejection = true;
        // Whether the program may run OnePass; a set program never does.
        boolean runsOnePass = true;
        Dialect dialect;

        Encoding encoding = Encoding.UTF8;
        int maxInstructions;
        long maxMemory;

        CompilerState(CaseFolding caseFolding)
        {
            this.caseFolding = requireNonNull(caseFolding, "caseFolding is null");
        }

        void setup(int flags, long maxMemory, Dialect dialect)
        {
            this.dialect = requireNonNull(dialect, "dialect is null");
            this.maxMemory = maxMemory;
            if ((flags & Regexp.LATIN1) != 0) {
                encoding = Encoding.LATIN1;
            }
            if (maxMemory <= 0) {
                maxInstructions = 100_000;  // more than enough
                return;
            }
            if (maxMemory <= PROGRAM_OVERHEAD_BYTES) {
                throw instructionLimitExceeded(maxMemory, 0);
            }

            long availableInstructionCount = maxUnflattenedInstructions(maxMemory);
            if (availableInstructionCount <= 0) {
                // Upstream leaves max_ninst_ at zero here and every allocation fails, which surfaces
                // as a compile failure rather than an argument error.
                throw instructionLimitExceeded(maxMemory, 0);
            }
            maxInstructions = (int) availableInstructionCount;
        }

        /// Compiles every node after its children, in the same order and with the same visit limit as
        /// [RegexpWalker#walkExponential], without allocating per-node walker state. A Java REPEAT
        /// visits its body once per copy it compiles, where the walker visits it once. When a node
        /// is compiled, its children's fragments are the top `childCount` entries of the
        /// fragment stack.
        private Fragment compileTree(Regexp root, int maxVisits)
        {
            Regexp[] nodes = new Regexp[16];
            int[] nextChildIndexes = new int[16];
            Fragment[] childFragments = new Fragment[16];
            int depth = 1;
            int childFragmentCount = 0;
            int visitCount = 1;
            nodes[0] = root;
            while (true) {
                Regexp node = nodes[depth - 1];
                int childIndex = nextChildIndexes[depth - 1];
                if (childIndex < compiledChildCount(node)) {
                    nextChildIndexes[depth - 1] = childIndex + 1;
                    if (++visitCount > maxVisits) {
                        // A finite budget bounds the visit limit, so exceeding it is a budget failure.
                        if (maxMemory > 0) {
                            throw instructionLimitExceeded(maxMemory, maxInstructions);
                        }
                        throw new RegexpCompileException("regexp compilation exceeded walkExponential limit");
                    }
                    if (depth == nodes.length) {
                        nodes = Arrays.copyOf(nodes, depth * 2);
                        nextChildIndexes = Arrays.copyOf(nextChildIndexes, depth * 2);
                    }
                    nodes[depth] = node.op() == RegexpOp.REPEAT ? node.child(0) : node.child(childIndex);
                    nextChildIndexes[depth] = 0;
                    depth++;
                    continue;
                }

                int childCount = compiledChildCount(node);
                int firstChildIndex = childFragmentCount - childCount;
                Fragment fragment = compileNode(node, childFragments, firstChildIndex, childCount);
                Arrays.fill(childFragments, firstChildIndex, childFragmentCount, null);
                childFragmentCount = firstChildIndex;
                nodes[--depth] = null;
                if (depth == 0) {
                    // The nullable-loop workspace is done; drop it so it does not stay live
                    // through flattening.
                    nullableLoopClones = null;
                    nullableLoopWalk = null;
                    return fragment;
                }
                if (childFragmentCount == childFragments.length) {
                    childFragments = Arrays.copyOf(childFragments, childFragmentCount * 2);
                }
                childFragments[childFragmentCount++] = fragment;
            }
        }

        /// Returns how many child fragments a node compiles from. A Java counted repetition, the only
        /// REPEAT node simplification leaves, compiles its body once per copy that
        /// [#javaCountedLoop] links; a REPEAT in any other dialect fails in [#compileNode].
        private int compiledChildCount(Regexp node)
        {
            if (node.op() == RegexpOp.REPEAT && dialect == Dialect.JAVA) {
                return node.max() == -1 ? node.min() : node.max();
            }
            return node.childCount();
        }

        private Fragment compileNode(Regexp regexp, Fragment[] childFragments, int firstChildIndex, int childCount)
        {
            return switch (regexp.op()) {
                case NO_MATCH -> noMatch();
                case EMPTY_MATCH -> noOperation();
                case HAVE_MATCH -> {
                    Fragment fragment = match(regexp.matchId());
                    if (setAnchorBoth) {
                        fragment = concatenate(emptyWidth(EmptyOp.EMPTY_END_TEXT), fragment);
                    }
                    yield fragment;
                }
                case CONCAT -> {
                    Fragment fragment = childFragments[firstChildIndex];
                    for (int childIndex = 1; childIndex < childCount; childIndex++) {
                        fragment = concatenate(fragment, childFragments[firstChildIndex + childIndex]);
                    }
                    yield fragment;
                }
                case ALTERNATE -> {
                    Fragment fragment = childFragments[firstChildIndex];
                    for (int childIndex = 1; childIndex < childCount; childIndex++) {
                        fragment = alternate(fragment, childFragments[firstChildIndex + childIndex]);
                    }
                    yield fragment;
                }
                case STAR -> repeatUnbounded(childFragments[firstChildIndex], (regexp.parseFlags() & Regexp.NON_GREEDY) != 0, true);
                case PLUS -> repeatUnbounded(childFragments[firstChildIndex], (regexp.parseFlags() & Regexp.NON_GREEDY) != 0, false);
                case QUEST -> quest(childFragments[firstChildIndex], (regexp.parseFlags() & Regexp.NON_GREEDY) != 0);
                case REPEAT -> {
                    if (dialect != Dialect.JAVA) {
                        throw new RegexpCompileException("REPEAT must be simplified before compilation");
                    }
                    yield javaCountedLoop(regexp, childFragments, firstChildIndex, childCount);
                }
                case CAPTURE -> capture(childFragments[firstChildIndex], regexp.captureIndex());
                case LITERAL -> (regexp.parseFlags() & Regexp.FULL_CASE_FOLD) != 0
                        ? fullCaseFoldLiteral(new int[] {regexp.rune()})
                        : literal(
                        regexp.rune(),
                        (regexp.parseFlags() & Regexp.FOLD_CASE) != 0,
                        (regexp.parseFlags() & Regexp.LATIN1) != 0);
                case LITERAL_STRING -> (regexp.parseFlags() & Regexp.FULL_CASE_FOLD) != 0
                        ? fullCaseFoldLiteral(regexp.runes())
                        : literalString(
                        regexp.runes(),
                        (regexp.parseFlags() & Regexp.FOLD_CASE) != 0,
                        (regexp.parseFlags() & Regexp.LATIN1) != 0);
                case ANY_CHAR -> anyChar();
                case ANY_BYTE -> {
                    compiledAnyByte = true;
                    yield byteRange(0x00, 0xFF, false);
                }
                case CHAR_CLASS -> charClass(regexp.charClass(), encoding == Encoding.LATIN1 || (regexp.parseFlags() & Regexp.LATIN1) != 0);
                case BEGIN_LINE -> emptyWidth(beginLineAssertion(regexp, reversed));
                case END_LINE -> emptyWidth(endLineAssertion(regexp, reversed));
                case BEGIN_TEXT -> emptyWidth(reversed ? EmptyOp.EMPTY_END_TEXT : EmptyOp.EMPTY_BEGIN_TEXT);
                case END_TEXT -> emptyWidth(endTextAssertion(regexp, reversed));
                // A Rust Unicode \b also carries JAVA_WORD_BOUNDARY and goes to wordBoundaryAssertion;
                // a Rust start, end, or half boundary goes to rustWordAssertion.
                case WORD_BOUNDARY -> emptyWidth((regexp.parseFlags() & (Regexp.RUST_ASSERTION | Regexp.JAVA_WORD_BOUNDARY)) == Regexp.RUST_ASSERTION
                        ? rustWordAssertion(regexp, reversed)
                        : wordBoundaryAssertion(regexp, false));
                case NO_WORD_BOUNDARY -> emptyWidth(wordBoundaryAssertion(regexp, true));
            };
        }

        private static int beginLineAssertion(Regexp regexp, boolean reversed)
        {
            if ((regexp.parseFlags() & Regexp.RUST_ASSERTION) != 0) {
                return reversed ? EmptyOp.EMPTY_RUST_CRLF_END_LINE : EmptyOp.EMPTY_RUST_CRLF_BEGIN_LINE;
            }
            int line = reversed ? EmptyOp.EMPTY_END_LINE : EmptyOp.EMPTY_BEGIN_LINE;
            if ((regexp.parseFlags() & Regexp.TRINO_LINE) != 0) {
                return reversed ? EmptyOp.EMPTY_TRINO_END_LINE : EmptyOp.EMPTY_TRINO_BEGIN_LINE;
            }
            if ((regexp.parseFlags() & Regexp.JAVA_LINE) == 0) {
                return line;
            }
            int javaLine = reversed ? EmptyOp.EMPTY_JAVA_END_LINE : EmptyOp.EMPTY_JAVA_BEGIN_LINE;
            // Java multiline caret excludes end-of-input even with UNIX_LINES.
            // Intersecting the existing assertions restricts it to LF boundaries.
            return (regexp.parseFlags() & Regexp.JAVA_UNIX_LINES) != 0 ? line | javaLine : javaLine;
        }

        private static int endLineAssertion(Regexp regexp, boolean reversed)
        {
            if ((regexp.parseFlags() & Regexp.RUST_ASSERTION) != 0) {
                return reversed ? EmptyOp.EMPTY_RUST_CRLF_BEGIN_LINE : EmptyOp.EMPTY_RUST_CRLF_END_LINE;
            }
            if ((regexp.parseFlags() & Regexp.JAVA_LINE) != 0) {
                return reversed ? EmptyOp.EMPTY_JAVA_BEGIN_LINE : EmptyOp.EMPTY_JAVA_END_LINE;
            }
            return reversed ? EmptyOp.EMPTY_BEGIN_LINE : EmptyOp.EMPTY_END_LINE;
        }

        private static int endTextAssertion(Regexp regexp, boolean reversed)
        {
            if ((regexp.parseFlags() & Regexp.JAVA_FINAL_END) != 0) {
                return EmptyOp.EMPTY_JAVA_END_TEXT_OR_FINAL_TERMINATOR;
            }
            if ((regexp.parseFlags() & Regexp.FINAL_LINE_END) != 0) {
                return EmptyOp.EMPTY_END_TEXT_OR_FINAL_NEWLINE;
            }
            return reversed ? EmptyOp.EMPTY_BEGIN_TEXT : EmptyOp.EMPTY_END_TEXT;
        }

        private static int wordBoundaryAssertion(Regexp regexp, boolean negate)
        {
            if ((regexp.parseFlags() & Regexp.JAVA_WORD_BOUNDARY) != 0) {
                UnicodeGroups.initializeWordFlags();
                if ((regexp.parseFlags() & Regexp.RUST_ASSERTION) != 0) {
                    return negate ? EmptyOp.EMPTY_RUST_NO_UNICODE_WORD_BOUNDARY : EmptyOp.EMPTY_RUST_UNICODE_WORD_BOUNDARY;
                }
                boolean unicodeCharacterClass = (regexp.parseFlags() & Regexp.JAVA_UNICODE_CHARACTER_CLASS) != 0;
                if (unicodeCharacterClass) {
                    return negate ? EmptyOp.EMPTY_JAVA_NO_UNICODE_WORD_BOUNDARY : EmptyOp.EMPTY_JAVA_UNICODE_WORD_BOUNDARY;
                }
                return negate ? EmptyOp.EMPTY_JAVA_NO_WORD_BOUNDARY : EmptyOp.EMPTY_JAVA_WORD_BOUNDARY;
            }
            if ((regexp.parseFlags() & Regexp.UNICODE_WORD_BOUNDARY) != 0) {
                UnicodeGroups.initializeWordFlags();
                return negate ? EmptyOp.EMPTY_NO_UNICODE_WORD_BOUNDARY : EmptyOp.EMPTY_UNICODE_WORD_BOUNDARY;
            }
            return negate ? EmptyOp.EMPTY_NO_WORD_BOUNDARY : EmptyOp.EMPTY_WORD_BOUNDARY;
        }

        // A start boundary has a non-word character before it and a word character after it; an end
        // boundary is the mirror image, and a half boundary checks only the non-word side, which
        // for Unicode word characters must also decode as UTF-8 unless it is the start or end of
        // the text. A reversed program reads the text after a position as before it.
        private static int rustWordAssertion(Regexp regexp, boolean reversed)
        {
            boolean unicode = (regexp.parseFlags() & Regexp.JAVA_UNICODE_CHARACTER_CLASS) != 0;
            if (unicode) {
                UnicodeGroups.initializeWordFlags();
            }
            boolean nonWordAfter = ((regexp.parseFlags() & Regexp.RUST_WORD_END) != 0) != reversed;
            int nonWordSide;
            int wordSide;
            int validSide;
            if (nonWordAfter) {
                nonWordSide = unicode ? EmptyOp.EMPTY_RUST_UNICODE_NON_WORD_AFTER : EmptyOp.EMPTY_RUST_NON_WORD_AFTER;
                wordSide = unicode ? EmptyOp.EMPTY_RUST_UNICODE_WORD_BEFORE : EmptyOp.EMPTY_RUST_WORD_BEFORE;
                validSide = unicode ? EmptyOp.EMPTY_RUST_UNICODE_VALID_AFTER : 0;
            }
            else {
                nonWordSide = unicode ? EmptyOp.EMPTY_RUST_UNICODE_NON_WORD_BEFORE : EmptyOp.EMPTY_RUST_NON_WORD_BEFORE;
                wordSide = unicode ? EmptyOp.EMPTY_RUST_UNICODE_WORD_AFTER : EmptyOp.EMPTY_RUST_WORD_AFTER;
                validSide = unicode ? EmptyOp.EMPTY_RUST_UNICODE_VALID_BEFORE : 0;
            }
            return (regexp.parseFlags() & Regexp.RUST_WORD_HALF) != 0 ? nonWordSide | validSide : nonWordSide | wordSide;
        }

        // Gives the program the rule Prog.emptyAssertionsStayOnCharacterBoundaries describes when
        // the caller asks for it and the program is UTF-8 without \C; computeByteMap drops it
        // from a program without an assertion it changes. A \C keeps RE2's filter alone: the
        // rule would let a \C alternative match where the filter skips an empty alternative
        // that shadows it.
        void recordCharacterBoundaryRule(boolean emptyAssertionsStayOnCharacterBoundaries)
        {
            program.setEmptyAssertionsStayOnCharacterBoundaries(emptyAssertionsStayOnCharacterBoundaries && encoding == Encoding.UTF8 && !compiledAnyByte);
        }

        private Prog finish(CompileStage stage)
        {
            if (stage.ordinal() >= CompileStage.OPTIMIZED.ordinal()) {
                program.dropImpliedJavaCaretExclusions();
                program.optimize();
            }
            if (stage.ordinal() >= CompileStage.FLATTENED.ordinal()) {
                // Flattening copies each list's epsilon closure, so an instruction reachable from
                // many lists is copied into each of them, and the flattened program can grow with
                // the square of the program the instruction budget bounds. Charge each flattened
                // instruction as it is emitted, so an oversized program fails before it is built.
                program.flatten(skipDominatorPass, maxFlattenedInstructions(maxMemory), maxMemory, measuresRejection);
                // The capture engines read the program's own words once each greedy alt-match
                // carries its greedy bit. Mark them now, so no search writes to the words that
                // other searches of the published program read.
                program.getOrCreateCaptureInstructionWords();
                if (maxMemory > 0) {
                    // A BitState search gets the program's whole share as its own allowance, as a
                    // capture NFA search does in Nfa.planCaptureSearches, which CompiledPattern.build
                    // calls.
                    program.limitBitStateMemory(maxMemory);
                }
            }
            if (stage.ordinal() >= CompileStage.BYTEMAP.ordinal()) {
                program.computeByteMap(runsOnePass);
            }
            if (stage == CompileStage.BYTEMAP) {
                long dfaMemory = DEFAULT_DFA_MEMORY;
                if (maxMemory > 0) {
                    // The program keeps what the flatten charge counted, so the DFA caches get
                    // only the rest of the budget.
                    dfaMemory = maxMemory - estimatedProgramMemory(program);
                }
                program.setDfaMemory(dfaMemory);
            }
            return program;
        }

        private int add(long word)
        {
            if (program.size() + 1 > maxInstructions) {
                throw limitExceeded();
            }
            return program.add(word);
        }

        // An unbudgeted compile has a fixed instruction limit, and needs no budget to report.
        private RegexpCompileMemoryLimitException limitExceeded()
        {
            return maxMemory > 0 ? instructionLimitExceeded(maxMemory, maxInstructions) : new RegexpCompileMemoryLimitException(maxMemory);
        }

        private Fragment noMatch()
        {
            return new Fragment();
        }

        private static boolean isNoMatch(Fragment fragment)
        {
            return fragment.begin == 0;
        }

        private Fragment concatenate(Fragment left, Fragment right)
        {
            if (isNoMatch(left) || isNoMatch(right)) {
                return noMatch();
            }

            // Elide no-op.
            long begin = program.word(left.begin);
            if (Prog.instOpcode(begin) == InstOp.NOP &&
                    PatchList.head(left.end) == (left.begin << 1) &&
                    Prog.instOut(begin) == 0) {
                PatchList.patch(program, left.end, right.begin);
                return right;
            }

            if (reversed) {
                PatchList.patch(program, right.end, left.begin);
                return new Fragment(right.begin, left.end, right.nullable && left.nullable);
            }

            PatchList.patch(program, left.end, right.begin);
            return new Fragment(left.begin, right.end, left.nullable && right.nullable);
        }

        private Fragment alternate(Fragment left, Fragment right)
        {
            if (isNoMatch(left)) {
                return right;
            }
            if (isNoMatch(right)) {
                return left;
            }

            int id = add(Prog.altWord(left.begin, right.begin));
            if (id < 0) {
                return noMatch();
            }

            return new Fragment(id, PatchList.append(program, left.end, right.end), left.nullable || right.nullable);
        }

        private Fragment repeatUnbounded(Fragment fragment, boolean nonGreedy, boolean zeroIterationsAllowed)
        {
            compiledLoop = true;
            // Trino and the JDK both end a loop, greedy or lazy, on an iteration that consumes
            // nothing: Joni's null check after the body skips the jump or push that would start
            // another iteration, and the JDK's Loop and LazyLoop nodes, which run a `*` or `+`
            // of a nondeterministic body, continue past the loop when an iteration ends where
            // it began. In both, each iteration runs the body from its start, so a nested loop
            // starts its count over.
            if (fragment.nullable && (dialect == Dialect.TRINO || dialect == Dialect.JAVA)) {
                return nullableLoop(fragment, nonGreedy, zeroIterationsAllowed);
            }
            // The crate compiles a loop of a body that can match the empty string as RE2 does but
            // searches that program unflattened, so the forward program keeps that priority when
            // flattened. A reverse program finds the longest match, which priority does not
            // change.
            if (dialect == Dialect.RUST && fragment.nullable && !reversed) {
                program.setKeepsNullableLoopPriority(true);
            }
            return zeroIterationsAllowed ? star(fragment, nonGreedy) : plus(fragment, nonGreedy);
        }

        /// Compiles a loop over a nullable body, which ends when an iteration consumes nothing.
        /// Only an iteration that consumed input reaches the choice between another iteration
        /// and the exit; a greedy loop tries another iteration first, and a lazy one the exit. A
        /// new iteration enters the body through the loop's pre-consumption copy of the body's
        /// start, which [#progressIteration] makes, so it shares no instruction with a loop nested
        /// in the body that the previous iteration is still repeating.
        private Fragment nullableLoop(Fragment fragment, boolean nonGreedy, boolean zeroIterationsAllowed)
        {
            Fragment emptyExit = noOperation();
            ProgressIteration iteration = progressIteration(fragment, emptyExit.begin, false);
            Fragment optionalIteration = quest(new Fragment(iteration.entry(), emptyExit.end, true), nonGreedy);
            PatchList.patch(program, iteration.consumedEnd(), optionalIteration.begin);
            if (zeroIterationsAllowed) {
                return optionalIteration;
            }
            // PLUS must enter the body once, but every boundary after a consuming iteration may
            // stop if the structurally nullable body cannot match at the new input position.
            return new Fragment(iteration.entry(), optionalIteration.end, true);
        }

        /// Compiles a Java repetition `x{min,max}` of a nullable body from one compiled copy of
        /// the body per iteration, by the JDK's Loop rule: an iteration that consumes nothing ends
        /// the whole repetition, even before `min` iterations. Each copy's paths that consume
        /// nothing go to the exit, and only a copy that consumed input continues to the next one.
        /// The copies from `min` on are optional, tried before the exit unless the repetition is
        /// lazy, and the last copy of `x{min,}` is a nullable loop.
        ///
        /// When the body matches empty only through an assertion, what the pattern matches can
        /// depend on the reading direction: `(?:^a?){2}` matches `a` read from the right, but not
        /// from the left, as the JDK reads it. From the left, the greedy first iteration takes the
        /// `a` and the second iteration's `^` fails; the first iteration then matches empty at
        /// `^`, which ends the repetition with the `a` unmatched. With two or more required copies,
        /// such a program has no reverse compilation. A body that can also match empty without an
        /// assertion ends a repetition wherever a later required copy would, so what the pattern
        /// matches does not change.
        private Fragment javaCountedLoop(Regexp regexp, Fragment[] copies, int firstCopyIndex, int copyCount)
        {
            int min = regexp.min();
            if (isNoMatch(copies[firstCopyIndex])) {
                return min == 0 ? noOperation() : noMatch();
            }
            boolean nonGreedy = (regexp.parseFlags() & Regexp.NON_GREEDY) != 0;
            boolean unbounded = regexp.max() == -1;
            int begin = 0;
            long consumedEnd = PatchList.EMPTY;
            long exits = PatchList.EMPTY;
            // The finite copies' paths that consume nothing share one exit, made with the first of
            // them; a lone unbounded copy is a loop with its own exit.
            int emptyExit = -1;
            for (int copyIndex = 0; copyIndex < copyCount; copyIndex++) {
                Fragment copy = copies[firstCopyIndex + copyIndex];
                int entry;
                long nextConsumedEnd;
                if (unbounded && copyIndex == copyCount - 1) {
                    compiledLoop = true;
                    Fragment loop = nullableLoop(copy, nonGreedy, false);
                    entry = loop.begin;
                    nextConsumedEnd = PatchList.EMPTY;
                    exits = PatchList.append(program, exits, loop.end);
                }
                else {
                    if (emptyExit < 0) {
                        Fragment exit = noOperation();
                        emptyExit = exit.begin;
                        exits = PatchList.append(program, exits, exit.end);
                    }
                    // Every copy is the same body, so the first one answers for all.
                    ProgressIteration iteration = progressIteration(copy, emptyExit, copyIndex == 0 && min >= 2);
                    if (iteration.emptyOnlyThroughAssertion()) {
                        if (reversed) {
                            throw new RegexpCompileException("Java counted repetitions of a body that matches empty only through an assertion do not support reverse compilation");
                        }
                        program.setHasDirectionalRepetition(true);
                    }
                    entry = iteration.entry();
                    nextConsumedEnd = iteration.consumedEnd();
                }
                if (copyIndex >= min) {
                    Fragment optionalCopy = quest(new Fragment(entry, PatchList.EMPTY, true), nonGreedy);
                    entry = optionalCopy.begin;
                    exits = PatchList.append(program, exits, optionalCopy.end);
                }
                if (copyIndex == 0) {
                    begin = entry;
                }
                else {
                    PatchList.patch(program, consumedEnd, entry);
                }
                consumedEnd = nextConsumedEnd;
            }
            return new Fragment(begin, PatchList.append(program, exits, consumedEnd), true);
        }

        /// One iteration of a nullable body, split by progress. The paths from `entry` that consume
        /// nothing end at the caller's empty exit, and the paths that consume reach `consumedEnd`.
        /// The paths that have consumed nothing yet run through a pre-consumption copy of the
        /// body's instructions up to its first byte. An instruction a path also reaches after
        /// consuming, through a loop inside the body, is cloned for that copy; every other one is
        /// reused in place and relinked, as nothing reaches it except through the copy. When the
        /// walk that tells them apart gives up, every one is cloned. When asked,
        /// `emptyOnlyThroughAssertion` reports whether every path to the empty exit passes an
        /// assertion.
        private record ProgressIteration(int entry, long consumedEnd, boolean emptyOnlyThroughAssertion) {}

        private ProgressIteration progressIteration(Fragment fragment, int emptyExit, boolean checkEmptyPaths)
        {
            Fragment consumedExit = noOperation();
            PatchList.patch(program, fragment.end, consumedExit.begin);

            int originalInstructionLimit = program.size();
            SparseSet bodyStates = markBodyStates(fragment.begin, consumedExit.begin);
            if (nullableLoopClones == null) {
                nullableLoopClones = new SparseIntArray(originalInstructionLimit);
            }
            else if (nullableLoopClones.maxSize() < originalInstructionLimit) {
                nullableLoopClones.resize(Math.max(originalInstructionLimit, nullableLoopClones.maxSize() + nullableLoopClones.maxSize() / 2));
            }
            SparseIntArray clones = nullableLoopClones;
            clones.clear();
            int entry = clonePreConsumptionInstruction(fragment.begin, consumedExit.begin, emptyExit, clones, bodyStates, originalInstructionLimit);

            // The clone table is also the work queue: clones made while linking are visited later in
            // this loop. An instruction reused in place is read and relinked in the same step.
            for (int cloneIndex = 0; cloneIndex < clones.size(); cloneIndex++) {
                int originalId = clones.denseIndexAt(cloneIndex);
                int cloneId = clones.denseValueAt(cloneIndex);
                long original = program.word(originalId);
                switch (Prog.instOpcode(original)) {
                    case ALT -> {
                        program.setInstOut(cloneId, clonePreConsumptionInstruction(
                                Prog.instOut(original),
                                consumedExit.begin,
                                emptyExit,
                                clones,
                                bodyStates,
                                originalInstructionLimit));
                        program.setInstOut1(cloneId, clonePreConsumptionInstruction(
                                Prog.instOut1(original),
                                consumedExit.begin,
                                emptyExit,
                                clones,
                                bodyStates,
                                originalInstructionLimit));
                    }
                    case CAPTURE, EMPTY_WIDTH, NOP -> program.setInstOut(cloneId, clonePreConsumptionInstruction(
                            Prog.instOut(original),
                            consumedExit.begin,
                            emptyExit,
                            clones,
                            bodyStates,
                            originalInstructionLimit));
                    case BYTE_RANGE -> {
                        // A byte clone keeps its original successor.
                    }
                    case ALT_MATCH, MATCH, FAIL -> throw new RegexpCompileException("invalid nullable-loop instruction: " + Prog.instOpcode(original));
                }
            }
            // The check reuses the walk set, so it runs only once the copy is linked.
            boolean emptyOnlyThroughAssertion = checkEmptyPaths && !reachesWithoutAssertion(entry, emptyExit);
            return new ProgressIteration(entry, consumedExit.end, emptyOnlyThroughAssertion);
        }

        /// Returns the walk set holding each state `id << 1 | consumed` that a path of the body from
        /// `entry` reaches, where `consumed` is 1 once the path has consumed a byte. Returns null
        /// when the walk gives up; the iteration then clones every instruction before the first
        /// byte. The body's paths leave it only through `consumedExit`, where the walk stops.
        ///
        /// The walk first follows the paths that have consumed nothing, the part the iteration
        /// copies, and then the paths after a byte. A nested loop's body holds the bodies inside
        /// it, which their own iterations already walked, so the second part stops after a
        /// constant times the first part's states, keeping a pattern's walks within a constant
        /// factor of its copies.
        private SparseSet markBodyStates(int entry, int consumedExit)
        {
            SparseSet states = clearedNullableLoopWalk(2 * program.size());
            // The set is also the work queue of both passes: states found while walking are
            // visited later in the same pass. A state after a byte waits for the second pass.
            states.insert(entry << 1);
            int prefixStates = 0;
            for (int stateIndex = 0; stateIndex < states.size(); stateIndex++) {
                int state = states.denseAt(stateIndex);
                if ((state & 1) == 0) {
                    prefixStates++;
                    insertSuccessorStates(states, state, consumedExit);
                }
            }
            long maxConsumedStates = (long) NULLABLE_LOOP_WALK_STATES_PER_PREFIX_STATE * prefixStates;
            int consumedStates = 0;
            for (int stateIndex = 0; stateIndex < states.size(); stateIndex++) {
                int state = states.denseAt(stateIndex);
                if ((state & 1) != 0) {
                    if (++consumedStates > maxConsumedStates) {
                        return null;
                    }
                    insertSuccessorStates(states, state, consumedExit);
                }
            }
            return states;
        }

        private void insertSuccessorStates(SparseSet states, int state, int consumedExit)
        {
            int id = state >> 1;
            if (id == consumedExit) {
                return;
            }
            int consumed = state & 1;
            long instruction = program.word(id);
            switch (Prog.instOpcode(instruction)) {
                case ALT -> {
                    states.insert(Prog.instOut(instruction) << 1 | consumed);
                    states.insert(Prog.instOut1(instruction) << 1 | consumed);
                }
                case CAPTURE, EMPTY_WIDTH, NOP -> states.insert(Prog.instOut(instruction) << 1 | consumed);
                case BYTE_RANGE -> states.insert(Prog.instOut(instruction) << 1 | 1);
                default -> {
                    // FAIL ends this path, and a body holds no match instruction.
                }
            }
        }

        /// Returns whether a path of the pre-consumption copy leads from `entry` to `target`
        /// through no assertion.
        private boolean reachesWithoutAssertion(int entry, int target)
        {
            SparseSet visited = clearedNullableLoopWalk(program.size());
            // The set is also the work queue.
            visited.insert(entry);
            for (int visitIndex = 0; visitIndex < visited.size(); visitIndex++) {
                int id = visited.denseAt(visitIndex);
                if (id == target) {
                    return true;
                }
                long instruction = program.word(id);
                switch (Prog.instOpcode(instruction)) {
                    case ALT -> {
                        visited.insert(Prog.instOut(instruction));
                        visited.insert(Prog.instOut1(instruction));
                    }
                    case CAPTURE, NOP -> visited.insert(Prog.instOut(instruction));
                    default -> {
                        // An assertion or FAIL ends the search of this path, and a byte consumes.
                    }
                }
            }
            return false;
        }

        private SparseSet clearedNullableLoopWalk(int maxSize)
        {
            if (nullableLoopWalk == null) {
                nullableLoopWalk = new SparseSet(maxSize);
            }
            else if (nullableLoopWalk.maxSize() < maxSize) {
                nullableLoopWalk.resize(Math.max(maxSize, nullableLoopWalk.maxSize() + nullableLoopWalk.maxSize() / 2));
            }
            nullableLoopWalk.clear();
            return nullableLoopWalk;
        }

        private int clonePreConsumptionInstruction(
                int originalId,
                int consumedExit,
                int emptyExit,
                SparseIntArray clones,
                SparseSet bodyStates,
                int originalInstructionLimit)
        {
            if (originalId == consumedExit) {
                return emptyExit;
            }
            // Instruction zero is FAIL. An edge to it, such as the body of a repetition of an
            // impossible class, never matches, so the clone keeps the same failing edge.
            if (originalId == 0) {
                return 0;
            }
            if (originalId < 0 || originalId >= originalInstructionLimit) {
                throw new RegexpCompileException("invalid nullable-loop instruction: " + originalId);
            }
            if (clones.hasIndex(originalId)) {
                return clones.getExisting(originalId);
            }

            // No path reaches this instruction after consuming, so once the iteration enters
            // through the copy, only the copy reaches it. When the walk gave up, it is cloned.
            if (bodyStates != null && !bodyStates.contains(originalId << 1 | 1)) {
                clones.setNew(originalId, originalId);
                return originalId;
            }
            long original = program.word(originalId);
            long clone = original;
            switch (Prog.instOpcode(original)) {
                case BYTE_RANGE -> {
                    // The cloned first byte enters the original graph after making progress.
                }
                case ALT -> clone = Prog.withInstOut1(Prog.withInstOut(clone, 0), 0);
                case CAPTURE, EMPTY_WIDTH, NOP -> clone = Prog.withInstOut(clone, 0);
                case ALT_MATCH, MATCH, FAIL -> throw new RegexpCompileException("invalid nullable-loop instruction: " + Prog.instOpcode(original));
            }
            int cloneId = add(clone);
            clones.setNew(originalId, cloneId);
            return cloneId;
        }

        private Fragment plus(Fragment fragment, boolean nonGreedy)
        {
            int id = add(Prog.altWord(0, 0));
            if (id < 0) {
                return noMatch();
            }

            long patchList;
            if (nonGreedy) {
                program.setInstOut(id, 0);
                program.setInstOut1(id, fragment.begin);
                patchList = PatchList.create(id << 1);
            }
            else {
                program.setInstOut(id, fragment.begin);
                program.setInstOut1(id, 0);
                patchList = PatchList.create((id << 1) | 1);
            }
            PatchList.patch(program, fragment.end, id);
            return new Fragment(fragment.begin, patchList, fragment.nullable);
        }

        private Fragment star(Fragment fragment, boolean nonGreedy)
        {
            if (fragment.nullable) {
                return quest(plus(fragment, nonGreedy), nonGreedy);
            }

            int id = add(Prog.altWord(0, 0));
            if (id < 0) {
                return noMatch();
            }

            long patchList;
            if (nonGreedy) {
                program.setInstOut(id, 0);
                program.setInstOut1(id, fragment.begin);
                patchList = PatchList.create(id << 1);
            }
            else {
                program.setInstOut(id, fragment.begin);
                program.setInstOut1(id, 0);
                patchList = PatchList.create((id << 1) | 1);
            }
            PatchList.patch(program, fragment.end, id);
            return new Fragment(id, patchList, true);
        }

        private Fragment quest(Fragment fragment, boolean nonGreedy)
        {
            if (isNoMatch(fragment)) {
                return noOperation();
            }

            int id = add(Prog.altWord(0, 0));
            if (id < 0) {
                return noMatch();
            }

            long patchList;
            if (nonGreedy) {
                program.setInstOut(id, 0);
                program.setInstOut1(id, fragment.begin);
                patchList = PatchList.create(id << 1);
            }
            else {
                program.setInstOut(id, fragment.begin);
                program.setInstOut1(id, 0);
                patchList = PatchList.create((id << 1) | 1);
            }
            return new Fragment(id, PatchList.append(program, patchList, fragment.end), true);
        }

        private Fragment capture(Fragment fragment, int captureIndex)
        {
            if (isNoMatch(fragment)) {
                return noMatch();
            }

            if (program.size() + 2 > maxInstructions) {
                throw limitExceeded();
            }

            int startId = program.add(Prog.captureWord(2 * captureIndex, fragment.begin));
            int endId = program.add(Prog.captureWord(2 * captureIndex + 1, 0));

            PatchList.patch(program, fragment.end, endId);
            return new Fragment(startId, PatchList.create(endId << 1), fragment.nullable);
        }

        private Fragment match(int matchId)
        {
            int id = add(Prog.matchWord(matchId));
            if (id < 0) {
                return noMatch();
            }
            return new Fragment(id, PatchList.EMPTY, false);
        }

        private Fragment noOperation()
        {
            int id = add(Prog.nopWord(0));
            if (id < 0) {
                return noMatch();
            }
            return new Fragment(id, PatchList.create(id << 1), true);
        }

        private Fragment emptyWidth(int empty)
        {
            int id = add(Prog.emptyWidthWord(empty, 0));
            if (id < 0) {
                return noMatch();
            }
            return new Fragment(id, PatchList.create(id << 1), true);
        }

        private Fragment byteRange(int low, int high, boolean foldCase)
        {
            int id = add(Prog.byteRangeWord(low, high, foldCase, 0));
            if (id < 0) {
                return noMatch();
            }
            return new Fragment(id, PatchList.create(id << 1), false);
        }

        private Fragment literal(int rune, boolean foldCase, boolean latin1)
        {
            if (latin1 || rune < 0x80) {
                return byteRange(rune, rune, foldCase);
            }
            byte[] utf8 = encodeUtf8(rune);
            Fragment fragment = byteRange(utf8[0] & 0xFF, utf8[0] & 0xFF, false);
            for (int i = 1; i < utf8.length; i++) {
                fragment = concatenate(fragment, byteRange(utf8[i] & 0xFF, utf8[i] & 0xFF, false));
            }
            return fragment;
        }

        private Fragment literalString(int[] runes, boolean foldCase, boolean latin1)
        {
            if (runes.length == 0) {
                return noOperation();
            }
            Fragment fragment = literal(runes[0], foldCase, latin1);
            for (int i = 1; i < runes.length; i++) {
                fragment = concatenate(fragment, literal(runes[i], foldCase, latin1));
            }
            return fragment;
        }

        private Fragment fullCaseFoldLiteral(int[] runes)
        {
            if (!caseFolding.requiresFullCaseFold(runes)) {
                Fragment fragment = charClass(caseFolding.simpleFoldClass(runes[0]));
                for (int index = 1; index < runes.length; index++) {
                    fragment = concatenate(fragment, charClass(caseFolding.simpleFoldClass(runes[index])));
                }
                return fragment;
            }
            program.setHasFullCaseFold(true);

            int[] foldedRunes = caseFolding.fold(runes);
            Fragment terminal = noOperation();
            if (reversed) {
                return reversedFullCaseFoldLiteral(foldedRunes, terminal);
            }
            Fragment[] suffixes = new Fragment[foldedRunes.length + 1];
            suffixes[foldedRunes.length] = terminal;

            for (int index = foldedRunes.length - 1; index >= 0; index--) {
                List<Integer> branchStarts = new ArrayList<>();
                addFullCaseFoldBranch(
                        branchStarts,
                        caseFolding.simpleFoldClass(foldedRunes[index]),
                        suffixes[index + 1]);

                for (UnicodeFullCaseFold.FoldToken token : caseFolding.multiCharacterTokensStartingWith(foldedRunes[index])) {
                    if (token.matches(foldedRunes, index)) {
                        addFullCaseFoldBranch(
                                branchStarts,
                                token.sourceRunes(),
                                suffixes[index + token.foldedRunes().length]);
                    }
                }

                int begin = branchStarts.getFirst();
                for (int branchIndex = 1; branchIndex < branchStarts.size(); branchIndex++) {
                    begin = add(Prog.altWord(begin, branchStarts.get(branchIndex)));
                }
                suffixes[index] = new Fragment(begin, terminal.end, false);
            }
            return suffixes[0];
        }

        // The forward graph mirrored: `prefixes[end]` matches, last byte first, the text whose
        // fold is the folded runes before `end`. It branches to the simple fold class of the rune
        // at `end - 1`, and to the source of each multi-character fold that ends at `end`, each
        // followed by the prefix before it. These are the forward graph's branches, so the
        // program matches the reverse of the same byte strings; their order does not matter, since
        // the reverse program runs longest-match.
        private Fragment reversedFullCaseFoldLiteral(int[] foldedRunes, Fragment terminal)
        {
            Fragment[] prefixes = new Fragment[foldedRunes.length + 1];
            prefixes[0] = terminal;
            for (int end = 1; end <= foldedRunes.length; end++) {
                List<Integer> branchStarts = new ArrayList<>();
                addFullCaseFoldBranch(branchStarts, caseFolding.simpleFoldClass(foldedRunes[end - 1]), prefixes[end - 1]);
                for (int length = 2; length <= caseFolding.maximumTokenLength() && length <= end; length++) {
                    int start = end - length;
                    for (UnicodeFullCaseFold.FoldToken token : caseFolding.multiCharacterTokensStartingWith(foldedRunes[start])) {
                        if (token.foldedRunes().length == length && token.matches(foldedRunes, start)) {
                            addFullCaseFoldBranch(branchStarts, token.sourceRunes(), prefixes[start]);
                        }
                    }
                }
                int begin = branchStarts.getFirst();
                for (int branchIndex = 1; branchIndex < branchStarts.size(); branchIndex++) {
                    begin = add(Prog.altWord(begin, branchStarts.get(branchIndex)));
                }
                prefixes[end] = new Fragment(begin, terminal.end, false);
            }
            return prefixes[foldedRunes.length];
        }

        private void addFullCaseFoldBranch(List<Integer> branchStarts, CharClass sourceRunes, Fragment suffix)
        {
            Fragment source = charClass(sourceRunes);
            PatchList.patch(program, source.end, suffix.begin);
            branchStarts.add(source.begin);
        }

        private Fragment dotStar()
        {
            return star(byteRange(0x00, 0xFF, false), true);
        }

        private Fragment anyChar()
        {
            // Parsers already represent newline-excluding dots as character classes.
            // ANY_CHAR also comes from full classes, whose meaning is independent of dot flags.
            beginRange();
            addRuneRange(0, Regexp.RUNEMAX, false, encoding == Encoding.LATIN1);
            return endRange();
        }

        private Fragment charClass(CharClass characterClass)
        {
            return charClass(characterClass, encoding == Encoding.LATIN1);
        }

        // A class matches bytes when the program is Latin-1 or the node carries LATIN1.
        private Fragment charClass(CharClass characterClass, boolean latin1)
        {
            if (characterClass.isEmpty()) {
                throw new RegexpCompileException("empty char class must be simplified before compilation");
            }

            boolean foldsAscii = characterClass.foldsAscii();

            beginRange();
            for (RuneRange runeRange : characterClass.ranges()) {
                if (foldsAscii && 'A' <= runeRange.low() && runeRange.high() <= 'Z') {
                    continue;
                }

                boolean shouldFold = foldsAscii;
                if ((runeRange.low() <= 'A' && 'z' <= runeRange.high()) || runeRange.high() < 'A' || 'z' < runeRange.low() ||
                        ('Z' < runeRange.low() && runeRange.high() < 'a')) {
                    shouldFold = false;
                }

                addRuneRange(runeRange.low(), runeRange.high(), shouldFold, latin1);
            }
            return endRange();
        }

        private void addRuneRange(int low, int high, boolean foldCase, boolean latin1)
        {
            if (latin1) {
                addRuneRangeLatin1(low, high, foldCase);
                return;
            }
            addRuneRangeUtf8(low, high, foldCase);
        }

        private void addRuneRangeLatin1(int low, int high, boolean foldCase)
        {
            if (low > high || low > 0xFF) {
                return;
            }
            if (high > 0xFF) {
                high = 0xFF;
            }
            addSuffix(uncachedRuneByteSuffix(low, high, foldCase, 0));
        }

        private void addRuneRangeUtf8(int low, int high, boolean foldCase)
        {
            splitUtf8Range(low, high, foldCase, this);
        }

        @Override
        public void addAllNonAscii()
        {
            add80To10ffff();
        }

        @Override
        public void addAscii(int low, int high, boolean foldCase)
        {
            addSuffix(uncachedRuneByteSuffix(low, high, foldCase, 0));
        }

        // Keep suffix caching and trie factoring aligned with compile.cc AddRuneRangeUTF8.
        @Override
        public void addEncodedRange(byte[] encodedLow, byte[] encodedHigh)
        {
            int id = 0;
            if (reversed) {
                for (int i = 0; i < encodedLow.length; i++) {
                    // In reverse UTF-8 mode: cache the leading byte; don't cache the last
                    // continuation byte; cache anything else iff it's a single byte (XX-XX).
                    int byteLow = encodedLow[i] & 0xFF;
                    int byteHigh = encodedHigh[i] & 0xFF;
                    if (i == 0 || (byteLow == byteHigh && i != encodedLow.length - 1)) {
                        id = cachedRuneByteSuffix(byteLow, byteHigh, false, id);
                    }
                    else {
                        id = uncachedRuneByteSuffix(byteLow, byteHigh, false, id);
                    }
                }
            }
            else {
                for (int i = encodedLow.length - 1; i >= 0; i--) {
                    // In forward UTF-8 mode: don't cache the leading byte; cache the last
                    // continuation byte; cache anything else iff it's a byte range (XX-YY).
                    int byteLow = encodedLow[i] & 0xFF;
                    int byteHigh = encodedHigh[i] & 0xFF;
                    if (i == encodedLow.length - 1 || (byteLow < byteHigh && i != 0)) {
                        id = cachedRuneByteSuffix(byteLow, byteHigh, false, id);
                    }
                    else {
                        id = uncachedRuneByteSuffix(byteLow, byteHigh, false, id);
                    }
                }
            }
            addSuffix(id);
        }

        // This decomposition follows compile.cc Add_80_10ffff to preserve its compact trie shape.
        private void add80To10ffff()
        {
            int id;
            if (reversed) {
                // Prefix factoring matters, but we don't have to handle it here
                // because the rune range trie logic takes care of that already.
                id = uncachedRuneByteSuffix(0xC2, 0xDF, false, 0);
                id = uncachedRuneByteSuffix(0x80, 0xBF, false, id);
                addSuffix(id);

                id = uncachedRuneByteSuffix(0xE0, 0xEF, false, 0);
                id = uncachedRuneByteSuffix(0x80, 0xBF, false, id);
                id = uncachedRuneByteSuffix(0x80, 0xBF, false, id);
                addSuffix(id);

                id = uncachedRuneByteSuffix(0xF0, 0xF4, false, 0);
                id = uncachedRuneByteSuffix(0x80, 0xBF, false, id);
                id = uncachedRuneByteSuffix(0x80, 0xBF, false, id);
                id = uncachedRuneByteSuffix(0x80, 0xBF, false, id);
                addSuffix(id);
            }
            else {
                // Suffix factoring matters - and we do have to handle it here.
                int oneContinuationByte = uncachedRuneByteSuffix(0x80, 0xBF, false, 0);
                id = uncachedRuneByteSuffix(0xC2, 0xDF, false, oneContinuationByte);
                addSuffix(id);

                int twoContinuationBytes = uncachedRuneByteSuffix(0x80, 0xBF, false, oneContinuationByte);
                id = uncachedRuneByteSuffix(0xE0, 0xEF, false, twoContinuationBytes);
                addSuffix(id);

                int threeContinuationBytes = uncachedRuneByteSuffix(0x80, 0xBF, false, twoContinuationBytes);
                id = uncachedRuneByteSuffix(0xF0, 0xF4, false, threeContinuationBytes);
                addSuffix(id);
            }
        }

        // Rune-range compilation helpers.
        private void beginRange()
        {
            runeCache.clear();
            runeRange.begin = 0;
            runeRange.end = PatchList.EMPTY;
            runeRange.nullable = false;
        }

        private Fragment endRange()
        {
            // Important: runeRange is compiler scratch state reused across range compilations.
            // Return a copy so subsequent beginRange()/addSuffix() calls can't mutate previously
            // returned fragments (which would corrupt PatchLists and can create cycles).
            return new Fragment(runeRange.begin, runeRange.end, runeRange.nullable);
        }

        private int uncachedRuneByteSuffix(int low, int high, boolean foldCase, int next)
        {
            Fragment fragment = byteRange(low, high, foldCase);
            if (isNoMatch(fragment)) {
                return 0;
            }
            if (next != 0) {
                PatchList.patch(program, fragment.end, next);
            }
            else {
                runeRange.end = PatchList.append(program, runeRange.end, fragment.end);
            }
            return fragment.begin;
        }

        private static long makeRuneCacheKey(int low, int high, boolean foldCase, int next)
        {
            // Match compile.cc MakeRuneCacheKey so equivalent suffixes share instructions.
            return ((long) next << 17) |
                    ((long) (low & 0xFF) << 9) |
                    ((long) (high & 0xFF) << 1) |
                    (foldCase ? 1L : 0L);
        }

        private int cachedRuneByteSuffix(int low, int high, boolean foldCase, int next)
        {
            long key = makeRuneCacheKey(low, high, foldCase, next);
            int existing = runeCache.get(key);
            if (existing != 0) {
                return existing;
            }
            int id = uncachedRuneByteSuffix(low, high, foldCase, next);
            runeCache.put(key, id);
            return id;
        }

        private boolean isCachedRuneByteSuffix(int id)
        {
            long instruction = program.word(id);
            long key = makeRuneCacheKey(Prog.instLo(instruction), Prog.instHi(instruction), Prog.instFoldCase(instruction), Prog.instOut(instruction));
            return runeCache.containsKey(key);
        }

        private void addSuffix(int id)
        {
            if (id == 0) {
                throw new RegexpCompileException("invalid suffix fragment");
            }

            if (runeRange.begin == 0) {
                runeRange.begin = id;
                return;
            }

            if (encoding == Encoding.UTF8) {
                runeRange.begin = addSuffixRecursive(runeRange.begin, id);
                return;
            }

            int alternateId = add(Prog.altWord(runeRange.begin, id));
            runeRange.begin = alternateId;
        }

        private boolean byteRangeEqual(int leftId, int rightId)
        {
            long left = program.word(leftId);
            long right = program.word(rightId);
            return Prog.instLo(left) == Prog.instLo(right) && Prog.instHi(left) == Prog.instHi(right) && Prog.instFoldCase(left) == Prog.instFoldCase(right);
        }

        private Fragment findByteRange(int root, int id)
        {
            long rootInstruction = program.word(root);
            if (Prog.instOpcode(rootInstruction) == InstOp.BYTE_RANGE) {
                if (byteRangeEqual(root, id)) {
                    return new Fragment(root, PatchList.EMPTY, false);
                }
                return noMatch();
            }

            while (Prog.instOpcode(rootInstruction) == InstOp.ALT) {
                int alternateInstructionId = Prog.instOut1(rootInstruction);
                if (byteRangeEqual(alternateInstructionId, id)) {
                    return new Fragment(root, PatchList.create((root << 1) | 1), false);
                }

                // CharClass is a sorted list of ranges, so if the alternate branch wasn't
                // what we're looking for, then we can stop immediately. Unfortunately, we
                // can't short-circuit the search in reverse mode.
                if (!reversed) {
                    return noMatch();
                }

                int nextInstructionId = Prog.instOut(rootInstruction);
                long nextInstruction = program.word(nextInstructionId);
                if (Prog.instOpcode(nextInstruction) == InstOp.ALT) {
                    root = nextInstructionId;
                    rootInstruction = nextInstruction;
                    continue;
                }
                if (byteRangeEqual(nextInstructionId, id)) {
                    return new Fragment(root, PatchList.create(root << 1), false);
                }
                return noMatch();
            }

            throw new RegexpCompileException("invalid rune suffix trie state");
        }

        private static final class RuneCache
        {
            private static final int INITIAL_CAPACITY = 16;

            private long[] keys;
            private int[] instructionIds;
            private int mask;
            private int maximumSize;
            private int size;

            public int get(long key)
            {
                if (instructionIds == null) {
                    return 0;
                }
                int index = SeededHash.hash(key) & mask;
                while (instructionIds[index] != 0) {
                    if (keys[index] == key) {
                        return instructionIds[index];
                    }
                    index = (index + 1) & mask;
                }
                return 0;
            }

            public boolean containsKey(long key)
            {
                return get(key) != 0;
            }

            public void put(long key, int instructionId)
            {
                if (instructionIds == null) {
                    keys = new long[INITIAL_CAPACITY];
                    instructionIds = new int[INITIAL_CAPACITY];
                    mask = INITIAL_CAPACITY - 1;
                    maximumSize = maximumSize(INITIAL_CAPACITY);
                }
                if (size >= maximumSize) {
                    resize();
                }
                putWithoutResize(key, instructionId);
            }

            public void clear()
            {
                if (instructionIds != null) {
                    Arrays.fill(instructionIds, 0);
                }
                size = 0;
            }

            private void resize()
            {
                long[] oldKeys = keys;
                int[] oldInstructionIds = instructionIds;

                int capacity = oldInstructionIds.length * 2;
                keys = new long[capacity];
                instructionIds = new int[capacity];
                mask = capacity - 1;
                maximumSize = maximumSize(capacity);
                size = 0;

                for (int index = 0; index < oldInstructionIds.length; index++) {
                    int instructionId = oldInstructionIds[index];
                    if (instructionId != 0) {
                        putWithoutResize(oldKeys[index], instructionId);
                    }
                }
            }

            private void putWithoutResize(long key, int instructionId)
            {
                int index = SeededHash.hash(key) & mask;
                while (instructionIds[index] != 0) {
                    if (keys[index] == key) {
                        instructionIds[index] = instructionId;
                        return;
                    }
                    index = (index + 1) & mask;
                }
                keys[index] = key;
                instructionIds[index] = instructionId;
                size++;
            }

            private static int maximumSize(int capacity)
            {
                return capacity - (capacity >>> 2);
            }

            private SeededHash.Placement placement()
            {
                return SeededHash.Placement.of(instructionIds.length, slot -> instructionIds[slot] != 0, slot -> keys[slot]);
            }
        }

        private int addSuffixRecursive(int root, int id)
        {
            InstOp rootOpcode = Prog.instOpcode(program.word(root));
            if (rootOpcode != InstOp.ALT &&
                    rootOpcode != InstOp.BYTE_RANGE) {
                throw new RegexpCompileException("invalid rune suffix trie root");
            }

            Fragment matchingRange = findByteRange(root, id);
            if (isNoMatch(matchingRange)) {
                return add(Prog.altWord(root, id));
            }

            int byteRangeId;
            int matchingPatchPointer = PatchList.head(matchingRange.end);
            if (matchingPatchPointer == 0) {
                byteRangeId = root;
            }
            else if ((matchingPatchPointer & 1) != 0) {
                byteRangeId = Prog.instOut1(program.word(matchingRange.begin));
            }
            else {
                byteRangeId = Prog.instOut(program.word(matchingRange.begin));
            }

            if (isCachedRuneByteSuffix(byteRangeId)) {
                // We can't fiddle with cached suffixes, so make a clone of the head.
                long head = program.word(byteRangeId);
                int clone = add(Prog.byteRangeWord(Prog.instLo(head), Prog.instHi(head), Prog.instFoldCase(head), Prog.instOut(head)));

                byteRangeId = clone;
                if (matchingPatchPointer == 0) {
                    root = byteRangeId;
                }
                else if ((matchingPatchPointer & 1) != 0) {
                    program.setInstOut1(matchingRange.begin, byteRangeId);
                }
                else {
                    program.setInstOut(matchingRange.begin, byteRangeId);
                }
            }

            int suffixInstructionId = Prog.instOut(program.word(id));
            if (!isCachedRuneByteSuffix(id)) {
                // Free the head instead of leaving it unreachable.
                program.removeLastInst(id);
            }

            suffixInstructionId = addSuffixRecursive(Prog.instOut(program.word(byteRangeId)), suffixInstructionId);
            program.setInstOut(byteRangeId, suffixInstructionId);
            return root;
        }
    }

    /// Packs the head and tail output pointers into one primitive compiler value.
    private static final class PatchList
    {
        static final long EMPTY = 0;

        private PatchList() {}

        static long create(int patchPointer)
        {
            return pack(patchPointer, patchPointer);
        }

        static int head(long patchList)
        {
            return (int) (patchList >>> Integer.SIZE);
        }

        static void patch(Prog program, long patchList, int target)
        {
            int patchPointer = head(patchList);
            while (patchPointer != 0) {
                int instructionId = patchPointer >>> 1;
                long instruction = program.word(instructionId);
                if ((patchPointer & 1) != 0) {
                    patchPointer = Prog.instOut1(instruction);
                    program.setInstOut1(instructionId, target);
                }
                else {
                    patchPointer = Prog.instOut(instruction);
                    program.setInstOut(instructionId, target);
                }
            }
        }

        static long append(Prog program, long left, long right)
        {
            int leftHead = head(left);
            if (leftHead == 0) {
                return right;
            }
            int rightHead = head(right);
            if (rightHead == 0) {
                return left;
            }

            int leftTail = tail(left);
            if ((leftTail & 1) != 0) {
                program.setInstOut1(leftTail >>> 1, rightHead);
            }
            else {
                program.setInstOut(leftTail >>> 1, rightHead);
            }
            return pack(leftHead, tail(right));
        }

        private static int tail(long patchList)
        {
            return (int) patchList;
        }

        private static long pack(int head, int tail)
        {
            return ((long) head << Integer.SIZE) | (tail & 0xFFFF_FFFFL);
        }
    }

    private static final class Fragment
    {
        int begin;
        long end;
        boolean nullable;

        Fragment()
        {
            this(0, PatchList.EMPTY, false);
        }

        Fragment(int begin, long end, boolean nullable)
        {
            this.begin = begin;
            this.end = end;
            this.nullable = nullable;
        }
    }
}
