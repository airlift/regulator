# Reverse DFA

When a caller needs the start of a match, a reverse DFA can search
backward from the end the forward DFA found.

For `[0-9]+` in `abc123xyz`, the forward DFA finds the end just after
`3`. Several matches end there, including `3`, `23` and `123`. An anchored
reverse DFA searches backward from that end for the longest match. It
reaches the leftmost possible start, the digit `1` at byte offset `3`.

## Public search flow

In a two-pass search, `CompiledPattern.matchOnOrdinaryEngine` uses the
forward match policy to select the end. The reverse pass fixes that end
and uses `LONGEST_MATCH` even for a leftmost-first pattern. A capture
engine can then fill in the groups inside that range.

See [the ordinary engine](ENGINE_MAP.md#the-ordinary-engine) for when a
search already knows a boundary or goes straight to a capture engine.
[Matcher iteration](ENGINE_MAP.md#matcher-iteration) can also recover
starts without a reverse search per match. If the reverse program is
unavailable or its DFA fails, the [fallback engines](ENGINE_MAP.md#when-the-dfa-fails)
can still find a match.

## Boundary semantics

With `wantMatchBoundary` set, `Dfa.search` returns a byte offset from the
start of its search window on success. The forward result is the exclusive
end and the reverse result is the inclusive start.

| Search for `[0-9]+` | Forward result | Reverse window | Reverse result |
|---|---|---|---|
| `[0, 9)` | `6` | `[0, 6)` | `3` |
| `[2, 9)` | `4` | `[2, 6)` | `1` |

Both searches find `[3, 6)` in `abc123xyz`. Add the window start to each
result to get the corresponding position in the input. Keep the same
assertion context in both passes. It can be a matcher region or the whole
input. Text, line and word boundaries can depend on bytes outside the
search window but inside that context.

## Reverse compilation

The compiler joins concatenated fragments in reverse order, swaps the
program's start and end anchors, and reverses directional assertions.

| Forward assertion | Reverse assertion |
|---|---|
| begin text | end text |
| end text | begin text |
| begin line | end line |
| end line | begin line |

Rust's CRLF line anchors swap the same way. Its word boundaries swap word start
with word end and start-half with end-half.

The runtime maps those assertions back to the original text context while
scanning bytes from right to left. Capturing-group numbering and byte offsets do
not change.

## Lifetime and memory

The pattern can retain the normalized suffix for reverse compilation.
For a [final-line reverse search](ENGINE_MAP.md#reverse-program), it
retains the suffix with its terminal final-line assertions lowered.
`CompiledPattern.reverseProg` compiles this expression on first use,
caches the program or the failure and releases the expression either way.
An [inner literal search](ENGINE_MAP.md#inner-literal-search) compiles
its separate reverse prefix program when the pattern is built.

See the [reverse program](ENGINE_MAP.md#reverse-program) for eligibility,
the [engine map](ENGINE_MAP.md#memory-budget) for how the programs share
the [memory budget](MEMORY_USAGE.md#the-memory-budget).

## Correct use

- Start a reverse pass only from a known forward end, except for the
  searches below. In a two-pass search, anchor the reverse pass at that
  end and search only the prefix of the window up to it.
- An [end anchor](ENGINE_MAP.md#reverse-program) fixes the end at the
  window end. A lowered final-line search starts there when the window
  ends at the context end. An inner literal search anchors its reverse
  prefix search at a literal hit. A [match start set](ENGINE_MAP.md#match-start-set)
  uses an unanchored reverse pass to collect multiple starts.
- Request a boundary when the exact start matters. An earliest-match
  search can stop as soon as it proves that a start exists.
- Check for `Dfa.SEARCH_NO_MATCH` (a miss) and `Dfa.SEARCH_FAILED` (no
  answer) before using the result as an offset. Keep offsets in bytes.
  The search never converts them to Unicode code-point indices.

## Tests

- `TestDfaSearchBoundaries` pins direct forward ends and reverse starts,
  including UTF-8 byte positions, anchors, and empty matches, context at a
  logical region's edges, and the anchor flags a reversed program swaps.
- `TestDfaSelfLoopScans` covers the reverse DFA's self-loop scans and skips.
- `Tester` checks the forward and reverse DFA boundaries of every case in the
  upstream and random corpora.
- `TestUpstreamDfa` and `TestDfaFailureRecovery` cover context outside the
  searched window.
- `TestPublicEngineAgreement` compares the public cascade with direct engines
  across full and non-zero windows.
