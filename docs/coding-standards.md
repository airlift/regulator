# Coding standards

Use [Airlift's code style](https://github.com/airlift/codestyle/blob/master/IntelliJIdea2019/Airlift.xml).
Import it into IntelliJ. Build and test commands live in [testing.md](testing.md).

## Implementation

- Use `Optional.orElseThrow()` rather than `Optional.get()`.
- Validate required constructor arguments with `requireNonNull`, with messages
  such as `"options is null"`.
- Add tests with each feature and repair. Follow [testing.md](testing.md) and
  the per-language correctness gate in
  [MAINTAINING_REGULATOR.md](MAINTAINING_REGULATOR.md).
- Protected matching loops need the maintenance guide's performance checks,
  including for seemingly cosmetic changes that alter generated code.

## Parser frontends

Each frontend owns its grammar and errors. Keep mutable state private to
each parse. When changing duplicated mechanics, check all four regex
parsers (`RegexpParser`, `TrinoRegexpParser`, `JavaRegexpParser`, and
`RustRegexpParser`) and run their focused syntax and differential tests.

Share small, stateless helpers such as those in `RegexpParserSupport` and
`Utf8` only when all callers need the same behavior and sharing makes each
parser easier to read. Document the common contract. Keep dialect flags,
callbacks, and per-token dispatch out of these helpers. If one language
diverges, give its frontend its own copy.

## Naming

Use domain terms consistently across related operations. Prefer descriptive
names to obscure abbreviations or names that merely repeat the Java type.
Existing conventional abbreviations can stay. Do not invent new ones to
shorten a name. Boolean names should make the true case clear.

Use `UPPER_CASE` for constants. A simple loop can use `i`. For nested or
non-trivial loops, give each index a distinct, descriptive name. Avoid
renaming established locals solely to impose a different naming preference.

## Comments

Explain invariants, intentional semantic differences, algorithm phases, and
non-obvious performance constraints. Preserve these explanations in dense
parser, concurrency, and bit-level code. Remove comments that only restate
obvious code, and check the remaining text against the implementation.

Write documentation comments as Markdown `///` comments. Use backticks for
code, `[reference]` links, lists, and fenced code blocks. Keep block tags
such as `@param` and inline tags without a Markdown equivalent, such as
`{@value}`. The [style check](../.mvn/checkstyle/markdown-documentation-comments.xml)
rejects lines starting with `/**` after optional whitespace, including
in Java sources under `tools/`.

Empty `catch` blocks must contain a short comment explaining why ignoring the
exception is intentional.
