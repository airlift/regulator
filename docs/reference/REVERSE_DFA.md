# Reverse DFA

A forward DFA finds where a match ends. When the caller also needs the start,
RE2 can search backward from that end with a reverse-compiled program. The
reverse DFA finds the original match start. Searches already using an NFA-style
engine for captures do not need this extra step.

## Public search flow

For an ordinary unanchored search, `CompiledPattern.matchOnOrdinaryEngine` performs:

1. A forward DFA search to find the selected match end.
2. A reverse DFA search over the prefix ending at that boundary to find the
   selected match start.
3. A capture engine only when the caller requested captures not already known
   from the two boundaries.

Some searches skip the reverse pass:

- When every match has the same byte length, the start is the end minus that
  length. A search for group zero alone whose match is empty at the search
  start knows that start.
- When the pattern allows it, a matcher that asks only for group zero runs a
  forward cursor. Besides those cases, a nullable pattern with no assertions
  starts its match where the search started, and a one-character match that
  ends in a valid UTF-8 character starts at that character's lead byte. A dense
  all-match operation, such as a count or `forEachMatch`, may instead take its
  starts from one reverse pass over the rest of its region
  ([match start set](../../REGULATOR_DECISIONS.md#match-start-set-for-dense-all-match-searches)).
  Other cursor matches still run the reverse pass.
- A leftmost-first unanchored search through a matcher that asks for groups
  beyond group zero runs one BitState pass instead of the forward, reverse, and
  capture passes, when OnePass cannot run the program and the search window is
  at least 4 KiB and within the program's unanchored BitState text limit.

A pattern with an inner literal search, in a search window of at least that
search's
[minimum](../../REGULATOR_DECISIONS.md#minimum-inner-literal-search-window),
first scans for the literal, skips a hit whose neighboring bytes no match can
hold, runs a reverse DFA of the prefix anchored at each other hit, and confirms
forward, except that a count whose matches all end at the literal's end
[stops there](../../REGULATOR_DECISIONS.md#inner-literal-counts-to-the-literal-end)
once the reverse DFA finds any start; it falls back to steps 1–3. A shorter
window runs steps 1–3, except that a gated one-byte search first checks a find
window for a hit that passes its gates, reporting no match without one.

End-anchored programs can start with an anchored reverse search. This quickly
rejects text whose suffix cannot match and avoids scanning every possible start
position from the left.

A pattern whose only assertions the DFA cannot run are final-line ends (Trino's
`$`, or Java's `$` or `\Z` under `UNIX_LINES`), each the last element of every
alternative and none left anywhere else, has a reverse program that lowers that
final-line end to `\n?\z`
([final-line reverse search](ENGINE_MAP.md#the-ordinary-engine)). An
unanchored search whose window ends its context starts with that program's
anchored reverse search from the window end, which rejects the window, answers a
boolean call, or finds the match start. Group zero of a pattern that cannot
consume a line feed ends at the window end or before its final line feed; other
calls run a capture engine anchored at that start.

If either DFA cannot be created, exhausts its cache without making progress, or
quits on text it cannot evaluate, the public matcher falls back to OnePass,
BitState, the position automaton, or the Pike NFA, in that order of preference,
as [the engine map](ENGINE_MAP.md#when-the-dfa-fails) describes.
A DFA failure means "try another engine," not "no match."

## Boundary semantics

`Dfa.search` returns a packed `long` containing the boundary and search status.
The boundary's meaning depends on direction:

- forward search: exclusive match end relative to the searched Slice window
- reverse search: inclusive match start relative to the searched Slice window

The reverse search must retain the complete original text as context. Beginning
and end assertions, line boundaries, and word boundaries can depend on bytes just
outside the searched prefix or window.

For a match `[3, 6)` in `abc123xyz`, the forward search returns `6`. The reverse
search scans the prefix `[0, 6)` and returns `3`.

## Reverse compilation

Reverse compilation reverses instruction order and swaps directional assertions:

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

The reverse program is compiled lazily, on first use, because boolean and
capture-engine paths do not always need it; the final-line reverse search
compiles it on its first search. `Re2` keeps the simplified required-prefix
suffix, or that suffix with its final-line end lowered, as that program's input
only when it fits the reverse share by itself, and releases it after the first
compile attempt; a pattern that keeps no input has no reverse program. An inner
literal search's reverse prefix program is compiled eagerly with the pattern.

Following upstream RE2:

- the forward program receives two thirds of `Options.maxMemory`
- the reverse program receives one third, less what an inner or window literal
  search retains from it
- a reverse longest-match DFA receives its program's complete remaining DFA
  allowance

While a dense all-match operation holds a match start set, the set's bitset is
reserved from the reverse longest-match DFA's free state memory, and the set's
many-match DFA borrows up to half of what is left and gives it back before the
longest-match DFA would refuse a state of its own.

An insufficient reverse compile budget is not fatal to an already valid `Re2`;
the current match falls back to another linear-time engine.

## Correct use

- Run reverse matching only after a forward end boundary is known, unless using
  the explicit end-anchored shortcut, the final-line reverse search from the end
  of a window that ends its context, or an inner literal search, whose reverse
  prefix search is anchored at a literal hit.
- Search the exact prefix ending at the forward boundary, not the complete input.
- Preserve the complete context slice when the search window is a subrange.
- Treat `Dfa.SEARCH_FAILED` separately from no match.
- Keep positions as byte offsets; no conversion to Unicode code-point indices is
  performed.

## Tests

- `TestDfaReverseSearch` covers direct reverse matching.
- `TestDfaReversePosition` checks exact two-phase boundaries, assertions,
  Unicode, and empty matches.
- `TestDfaContextFlags` covers context outside the searched window.
- `TestPublicEngineAgreement` compares the public cascade with direct engines
  across full and non-zero windows.
