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

import io.airlift.slice.Slice;
import io.airlift.slice.Slices;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static io.airlift.regulator.Regexp.MAX_REPEAT;
import static io.airlift.regulator.RegexpParserSupport.addFoldedRangeLatin1;
import static io.airlift.regulator.RegexpParserSupport.addGroup;
import static io.airlift.regulator.RegexpParserSupport.decodeHexDigit;
import static io.airlift.regulator.RegexpParserSupport.makeLiteralString;
import static io.airlift.regulator.RegexpParserSupport.wouldExceedRepeatLimit;
import static java.util.Objects.requireNonNull;

final class RegexpParser
{
    // RE2 syntax options outside the parse flags. They change only what the parser accepts and
    // how it resolves a name, so no parse node carries them.
    static final byte EXTENDED_UNICODE_PROPERTIES = 1;
    static final byte NO_ANY_BYTE_ESCAPE = 1 << 1;

    private RegexpParser() {}

    public static ParseResult parse(Slice pattern, int parseFlags)
    {
        return parse(pattern, parseFlags, (byte) 0);
    }

    static ParseResult parse(Slice pattern, int parseFlags, byte syntaxOptions)
    {
        requireNonNull(pattern, "pattern is null");
        if ((parseFlags & Regexp.LATIN1) == 0) {
            int invalidOffset = Utf8.firstInvalidOffset(pattern);
            if (invalidOffset >= 0) {
                throw new RegexpParseException(RegexpParseErrorCode.BAD_UTF8, null, invalidOffset);
            }
        }

        Parser parser = new Parser(pattern, parseFlags, syntaxOptions, CaseFolding.RE2);
        Regexp parsedRegexp = parser.parseRegexp();
        if (!parser.atEnd()) {
            // Unconsumed input at the top-level is typically a stray ')'.
            if (parser.peekByte() == ')') {
                throw parser.error(RegexpParseErrorCode.UNEXPECTED_PAREN, parser.errorArgAll());
            }
            throw parser.error(RegexpParseErrorCode.INTERNAL_ERROR, parser.errorArgAtCurrent());
        }
        // Upstream parse.cc canonicalizes, but it does not eliminate counted repetitions.
        // We keep compile-time simplify (repeat elimination, named class expansion) in the compiler pipeline.
        Regexp simplifiedRegexp = Simplifier.simplifyForParse(parsedRegexp, CaseFolding.RE2);
        // Simplification can remove a group that never matches, but the group keeps its name.
        Map<Integer, String> capturingGroupNames = parser.hasCaptureNames ? parsedRegexp.captureNames() : Map.of();
        return new ParseResult(simplifiedRegexp, parser.capturingGroupCount, capturingGroupNames, CaseFolding.RE2);
    }

    @SuppressWarnings("CharUsedInArithmeticContext")
    private static final class Parser
    {
        // Capture names permit Lu, Ll, Lt, Lm, Lo, Nl, Mn, Mc, Nd, and Pc categories.
        private static final CharClass VALID_CAPTURE_NAME = buildValidCaptureNameCharClass();
        // Upstream ParseInteger() reads at most nine digits of a repeat count.
        private static final int MAX_REPEAT_COUNT_DIGITS = 9;
        private static final CharClass PERL_DIGITS_CLASS = buildPerlDigitsCharClass();
        private static final CharClass PERL_SPACES_CLASS = buildPerlSpacesCharClass();
        private static final CharClass PERL_WORD_CLASS = buildPerlWordCharClass();

        private final byte[] bytes;
        private final int start;
        private final int end;
        private final CaseFolding caseFolding;
        private final boolean extendedUnicodeProperties;
        private final boolean anyByteEscape;
        private int index;

        private int flags;
        private int capturingGroupCount;
        private boolean hasCaptureNames;
        private boolean inQuote;
        // No ":]" starts at or after this position: a POSIX class lookahead searched from here and
        // found none. A later lookahead would search the same exhausted suffix.
        private int posixTerminatorAbsentFrom = Integer.MAX_VALUE;

        Parser(Slice pattern, int flags, byte syntaxOptions, CaseFolding caseFolding)
        {
            this.bytes = pattern.byteArray();
            this.start = pattern.byteArrayOffset();
            this.end = start + pattern.length();
            this.caseFolding = caseFolding;
            this.extendedUnicodeProperties = (syntaxOptions & EXTENDED_UNICODE_PROPERTIES) != 0;
            this.anyByteEscape = (syntaxOptions & NO_ANY_BYTE_ESCAPE) == 0;
            this.index = start;
            this.flags = flags;

            if ((flags & ~Regexp.ALL_PARSE_FLAGS) != 0) {
                throw error(RegexpParseErrorCode.INTERNAL_ERROR, null);
            }
        }

        boolean atEnd()
        {
            return index >= end;
        }

        private Slice errorArgAtCurrent()
        {
            if (index >= end) {
                return null;
            }
            int width = runeByteWidthAt(index);
            if (width <= 0) {
                return null;
            }
            return Slices.wrappedBuffer(bytes, index, width);
        }

        private Slice errorArgAll()
        {
            return Slices.wrappedBuffer(bytes, start, end - start);
        }

        private int runeByteWidthAt(int offset)
        {
            if (offset >= end) {
                return 0;
            }
            if ((flags & Regexp.LATIN1) != 0) {
                return 1;
            }
            long decoded = Utf8.decode(bytes, offset, end);
            int width = Utf8.decodedWidth(decoded);
            return Math.max(width, 0);
        }

        private RegexpParseException error(RegexpParseErrorCode errorCode, Slice invalidPatternSegment)
        {
            return new RegexpParseException(errorCode, invalidPatternSegment, Math.max(index - start, 0));
        }

        Regexp parseRegexp()
        {
            if ((flags & Regexp.LITERAL) != 0) {
                return parseLiteralString();
            }
            return parseExpression();
        }

        private Regexp parseLiteralString()
        {
            ExpressionBuilder expression = new ExpressionBuilder(flags);
            while (!atEnd()) {
                expression.add(literalFromRune(readRune(flags)));
            }
            return expression.build();
        }

        private Regexp parseExpression()
        {
            Deque<GroupFrame> groups = new ArrayDeque<>();
            groups.push(GroupFrame.root(flags));

            while (!atEnd()) {
                GroupFrame group = groups.peek();
                if (tryConsumeQuoteDirective()) {
                    continue;
                }
                int nextByte = peekByte();

                if (!inQuote && nextByte == '|') {
                    consumeByte('|');
                    group.expression().nextAlternative(flags);
                    continue;
                }

                if (!inQuote && nextByte == ')') {
                    if (groups.size() == 1) {
                        break;
                    }

                    consumeByte(')');
                    GroupFrame completed = groups.pop();
                    Regexp atom = completed.expression().build();
                    flags = completed.restoreFlags();
                    if (completed.capturing()) {
                        atom = Regexp.capture(completed.groupFlags(), atom, completed.captureIndex(), completed.name());
                    }
                    groups.peek().expression().add(parseRepeatSuffix(atom));
                    continue;
                }

                if (!inQuote && nextByte == '(') {
                    GroupFrame opened = parseGroupStart();
                    if (opened == null) {
                        group.expression().add(Regexp.emptyMatch(flags));
                    }
                    else {
                        groups.push(opened);
                    }
                    continue;
                }

                Regexp atom = parseRepeat();
                if (atom != null) {
                    group.expression().add(atom);
                }
            }

            if (groups.size() != 1) {
                throw error(RegexpParseErrorCode.MISSING_PAREN, errorArgAll());
            }
            return groups.pop().expression().build();
        }

        private static final class ExpressionBuilder
        {
            private final int expressionFlags;
            private int concatenationFlags;
            private final List<Regexp> alternatives = new ArrayList<>();
            private final List<Regexp> concatenation = new ArrayList<>();
            // Pending literal runes, flushed into one literal string node. Kept as a plain
            // array so accumulating a long literal does not box each rune.
            private int[] literalRunes = new int[16];
            private int literalRuneCount;
            private int literalFlags;

            ExpressionBuilder(int flags)
            {
                this.expressionFlags = flags;
                this.concatenationFlags = flags;
            }

            void add(Regexp atom)
            {
                if (atom.op() == RegexpOp.LITERAL) {
                    if (literalRuneCount > 0 && literalFlags != atom.parseFlags()) {
                        flushLiterals();
                    }
                    if (literalRuneCount == 0) {
                        literalFlags = atom.parseFlags();
                    }
                    if (literalRuneCount == literalRunes.length) {
                        literalRunes = Arrays.copyOf(literalRunes, literalRuneCount * 2);
                    }
                    literalRunes[literalRuneCount++] = atom.rune();
                    return;
                }

                flushLiterals();
                concatenation.add(atom);
            }

            void nextAlternative(int flags)
            {
                alternatives.add(buildConcatenation());
                concatenationFlags = flags;
            }

            Regexp build()
            {
                alternatives.add(buildConcatenation());
                if (alternatives.size() == 1) {
                    return alternatives.getFirst();
                }
                return Regexp.alternate(expressionFlags, alternatives);
            }

            private Regexp buildConcatenation()
            {
                flushLiterals();
                Regexp result;
                if (concatenation.isEmpty()) {
                    result = Regexp.emptyMatch(concatenationFlags);
                }
                else if (concatenation.size() == 1) {
                    result = concatenation.getFirst();
                }
                else {
                    result = Regexp.concat(concatenationFlags, List.copyOf(concatenation));
                }
                concatenation.clear();
                return result;
            }

            private void flushLiterals()
            {
                if (literalRuneCount == 0) {
                    return;
                }
                concatenation.add(makeLiteralString(literalFlags, literalRunes, literalRuneCount));
                literalRuneCount = 0;
            }
        }

        private record GroupFrame(
                ExpressionBuilder expression,
                int restoreFlags,
                int groupFlags,
                boolean capturing,
                int captureIndex,
                Slice name)
        {
            static GroupFrame root(int flags)
            {
                return new GroupFrame(new ExpressionBuilder(flags), flags, flags, false, -1, null);
            }
        }

        // repeat := atom (('*' | '+' | '?' | '{m,n}') '?'?)*
        private Regexp parseRepeat()
        {
            return parseRepeatSuffix(parseAtom());
        }

        private Regexp parseRepeatSuffix(Regexp atom)
        {
            boolean appliedRepeat = false;

            while (!atEnd()) {
                if (tryConsumeQuoteDirective()) {
                    // \Q and \E are syntax; they should not block repetition parsing.
                    continue;
                }
                if (inQuote) {
                    break;
                }
                int nextByte = peekByte();
                if (nextByte == '*' || nextByte == '+' || nextByte == '?' || nextByte == '{') {
                    if (nextByte == '{' && !isValidRepeatBrace()) {
                        break;
                    }

                    // Stacked repetition operators are a syntax error in Perl extensions mode.
                    // In non-Perl extensions mode, they are allowed and will be simplified later.
                    if (appliedRepeat && (flags & Regexp.PERL_EXTENSIONS) != 0) {
                        throw error(RegexpParseErrorCode.BAD_REPEAT_OP, errorArgAtCurrent());
                    }
                    atom = applyRepeat(atom);
                    appliedRepeat = true;
                    continue;
                }
                break;
            }

            return atom;
        }

        private boolean isValidRepeatBrace()
        {
            // Lookahead validation for repeat braces, matching C++ MaybeParseRepetition behavior.
            // Returns false if the syntax is invalid, causing '{' to be treated as literal.
            // C++ RE2 disallows leading zeros in repeat counts (e.g., {01} or {1,02}).
            int position = index + 1;

            // First number must exist and start with digit
            if (position >= end) {
                return false;
            }
            int firstByte = bytes[position] & 0xFF;
            if (firstByte < '0' || firstByte > '9') {
                return false;
            }

            // Check for leading zeros in first number
            if (firstByte == '0' && position + 1 < end) {
                int nextByte = bytes[position + 1] & 0xFF;
                if (nextByte >= '0' && nextByte <= '9') {
                    return false;
                }
            }

            position = skipRepeatCountDigits(position);
            if (position < 0 || position >= end) {
                return false;
            }

            int separatorByte = bytes[position] & 0xFF;
            if (separatorByte == ',') {
                position++;
                if (position >= end) {
                    return false;
                }
                int secondNumberByte = bytes[position] & 0xFF;
                separatorByte = secondNumberByte;
                if (secondNumberByte != '}') {
                    // Second number must exist and be valid
                    if (secondNumberByte < '0' || secondNumberByte > '9') {
                        return false;
                    }
                    // Check for leading zeros in second number
                    if (secondNumberByte == '0' && position + 1 < end) {
                        int nextByte = bytes[position + 1] & 0xFF;
                        if (nextByte >= '0' && nextByte <= '9') {
                            return false;
                        }
                    }
                    position = skipRepeatCountDigits(position);
                    if (position < 0 || position >= end) {
                        return false;
                    }
                    separatorByte = bytes[position] & 0xFF;
                }
            }

            return separatorByte == '}';
        }

        // Returns the position after the digits of a repeat count, or -1 when the count is too
        // long for upstream ParseInteger(), which stops before a tenth digit and so leaves the
        // brace as a literal.
        private int skipRepeatCountDigits(int position)
        {
            int digitsStart = position;
            while (position < end && (bytes[position] & 0xFF) >= '0' && (bytes[position] & 0xFF) <= '9') {
                position++;
            }
            return (position - digitsStart > MAX_REPEAT_COUNT_DIGITS) ? -1 : position;
        }

        private Regexp applyRepeat(Regexp atom)
        {
            if (atom == null) {
                throw missingRepeatArgument(errorArgAtCurrent());
            }

            int op = consumeByte();
            boolean greedyByDefault = (flags & Regexp.NON_GREEDY) == 0;

            int min = 0;
            int max = -1;
            RepetitionOperator repetitionOperator;

            if (op == '*') {
                repetitionOperator = RepetitionOperator.STAR;
            }
            else if (op == '+') {
                repetitionOperator = RepetitionOperator.PLUS;
                min = 1;
            }
            else if (op == '?') {
                repetitionOperator = RepetitionOperator.QUEST;
                max = 1;
            }
            else if (op == '{') {
                repetitionOperator = RepetitionOperator.REPEAT;
                int[] repetitionCounts = parseRepetitionCounts();
                min = repetitionCounts[0];
                max = repetitionCounts[1];
            }
            else {
                throw error(RegexpParseErrorCode.INTERNAL_ERROR, null);
            }

            boolean nonGreedy = !greedyByDefault;
            // Non-greedy operators (e.g. "*?") are only supported under Perl extensions.
            if ((flags & Regexp.PERL_EXTENSIONS) != 0 && !atEnd() && peekByte() == '?') {
                consumeByte('?');
                nonGreedy = greedyByDefault;
            }

            int nodeFlags = nonGreedy ? (flags | Regexp.NON_GREEDY) : (flags & ~Regexp.NON_GREEDY);

            return switch (repetitionOperator) {
                case STAR -> Regexp.star(nodeFlags, atom);
                case PLUS -> Regexp.plus(nodeFlags, atom);
                case QUEST -> Regexp.quest(nodeFlags, atom);
                case REPEAT -> {
                    // Match upstream: reject nested repetition whose worst-case expansion would exceed MAX_REPEAT.
                    // See re2/parse.cc PushRepetition() and RepetitionWalker.
                    if (wouldExceedRepeatLimit(atom, min, max)) {
                        throw error(RegexpParseErrorCode.REPEAT_SIZE, null);
                    }
                    yield Regexp.repeat(nodeFlags, atom, min, max);
                }
            };
        }

        // At a repetition operator with nothing to repeat. Upstream PushRepetition() checks the
        // counts before the operand, so {2,1} with no operand is still a size error.
        private RegexpParseException missingRepeatArgument(Slice invalidPatternSegment)
        {
            if (peekByte() == '{') {
                int braceStart = index;
                consumeByte('{');
                parseRepetitionCounts();
                index = braceStart;
            }
            return error(RegexpParseErrorCode.REPEAT_ARGUMENT, invalidPatternSegment);
        }

        private enum RepetitionOperator
        {
            STAR, PLUS, QUEST, REPEAT
        }

        private int[] parseRepetitionCounts()
        {
            int minRepetitions = parseDecimal();
            int maxRepetitions = minRepetitions;

            if (atEnd()) {
                throw error(RegexpParseErrorCode.MISSING_BRACKET, Slices.wrappedBuffer(bytes, index - 1, 1));
            }

            if (peekByte() == ',') {
                consumeByte(',');
                if (peekByte() == '}') {
                    maxRepetitions = -1;
                }
                else {
                    maxRepetitions = parseDecimal();
                }
            }

            if (atEnd() || consumeByte() != '}') {
                throw error(RegexpParseErrorCode.MISSING_BRACKET, errorArgAtCurrent());
            }

            if (minRepetitions < 0 || maxRepetitions < -1) {
                throw error(RegexpParseErrorCode.REPEAT_ARGUMENT, null);
            }
            // Match upstream PushRepetition(): an inverted range and a count over the limit are
            // both RepeatSize.
            if ((maxRepetitions != -1 && maxRepetitions < minRepetitions) || minRepetitions > MAX_REPEAT || maxRepetitions > MAX_REPEAT) {
                throw error(RegexpParseErrorCode.REPEAT_SIZE, null);
            }

            return new int[] {minRepetitions, maxRepetitions};
        }

        // atom := '(' ... ')' | '[' ... ']' | '.' | '^' | '$' | '\' escape | literal
        private Regexp parseAtom()
        {
            // Perl quoted literals: \Q...\E
            // These are syntax directives; they do not correspond to regexp operations themselves.
            do {
                if (atEnd()) {
                    return null;
                }
            }
            while (tryConsumeQuoteDirective());

            int nextByte = peekByte();
            if (inQuote) {
                return literalFromRune(readRune(flags));
            }

            // Repetition operators are not valid in atom position.
            // See upstream re2/parse.cc PushRepeatOp()/PushRepetition().
            if (nextByte == '*' || nextByte == '+' || nextByte == '?' || (nextByte == '{' && isValidRepeatBrace())) {
                throw missingRepeatArgument(Slices.wrappedBuffer(bytes, index, 1));
            }

            if (nextByte == '[') {
                return parseCharClass();
            }
            if (nextByte == '.') {
                consumeByte('.');
                if ((flags & Regexp.DOT_MATCHES_NEWLINE) != 0 && (flags & Regexp.NEVER_NEWLINE) == 0) {
                    return Regexp.anyChar(flags);
                }
                CharClassBuilder classBuilder = new CharClassBuilder();
                int maxRune = Regexp.maxRune(flags);
                if (maxRune < '\n') {
                    classBuilder.addRange(0, maxRune);
                }
                else {
                    if ('\n' > 0) {
                        classBuilder.addRange(0, '\n' - 1);
                    }
                    if ('\n' + 1 <= maxRune) {
                        classBuilder.addRange('\n' + 1, maxRune);
                    }
                }
                return Regexp.charClass(flags, classBuilder.toCharClass());
            }
            if (nextByte == '^') {
                consumeByte('^');
                return ((flags & Regexp.ONE_LINE) != 0) ? Regexp.beginText(flags) : Regexp.beginLine(flags);
            }
            if (nextByte == '$') {
                consumeByte('$');
                if ((flags & Regexp.ONE_LINE) != 0) {
                    return Regexp.endText(flags | Regexp.WAS_DOLLAR);
                }
                return Regexp.endLine(flags);
            }
            if (nextByte == '\\') {
                consumeByte('\\');
                return parseEscape();
            }

            return parseLiteral();
        }

        private boolean tryConsumeQuoteDirective()
        {
            if ((flags & Regexp.PERL_EXTENSIONS) == 0) {
                return false;
            }
            if (peekByte() != '\\' || index + 1 >= end) {
                return false;
            }
            int next = bytes[index + 1] & 0xFF;
            if (!inQuote && next == 'Q') {
                index += 2;
                inQuote = true;
                return true;
            }
            if (inQuote && next == 'E') {
                index += 2;
                inQuote = false;
                return true;
            }
            return false;
        }

        private GroupFrame parseGroupStart()
        {
            int groupFlags = flags;
            int groupStart = index;
            consumeByte('(');
            boolean capturing = (flags & Regexp.NEVER_CAPTURE) == 0;
            Slice name = null;
            int captureIndex = -1;

            if (!atEnd() && peekByte() == '?') {
                if ((flags & Regexp.PERL_EXTENSIONS) == 0) {
                    // Perl-style group syntax is only available under Perl extensions.
                    throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, 2));
                }
                consumeByte('?');
                // Look-around assertions are not supported. Match upstream error_arg formatting.
                // See upstream re2/parse.cc ParsePerlFlags() / parse_test.cc LookAround.ErrorArgs.
                if (!atEnd()) {
                    int c = peekByte();
                    if (c == '=' || c == '!') {
                        throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, 3));
                    }
                    if (c == '<' && index + 1 < end) {
                        int c2 = bytes[index + 1] & 0xFF;
                        if (c2 == '=' || c2 == '!') {
                            throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, 4));
                        }
                    }
                }
                if (!atEnd() && peekByte() == ':') {
                    consumeByte(':');
                    capturing = false;
                }
                else if (!atEnd() && peekByte() == 'P') {
                    // (?P<name>...)
                    consumeByte('P');
                    if (atEnd() || consumeByte() != '<') {
                        throw error(RegexpParseErrorCode.BAD_NAMED_CAPTURE, errorArgAtCurrent());
                    }
                    name = parseCaptureName(groupStart, '>');
                }
                else if (!atEnd() && peekByte() == '<') {
                    // (?<name>...)
                    consumeByte('<');
                    name = parseCaptureName(groupStart, '>');
                }
                else {
                    // Inline flags like (?m), (?-m), (?s:...), (?U:...), ...
                    int saved = flags;
                    flags = parseInlineFlags(saved, groupStart);

                    if (atEnd()) {
                        throw error(RegexpParseErrorCode.MISSING_PAREN, errorArgAll());
                    }
                    if (peekByte() == ')') {
                        // Directive: update flags for remainder of the current parse scope.
                        consumeByte(')');
                        return null;
                    }
                    if (peekByte() != ':') {
                        throw error(RegexpParseErrorCode.BAD_PERL_OP, errorArgAtCurrent());
                    }
                    consumeByte(':');
                    return new GroupFrame(new ExpressionBuilder(flags), saved, groupFlags, false, -1, null);
                }
            }

            if (capturing) {
                capturingGroupCount++;
                captureIndex = capturingGroupCount;
            }
            return new GroupFrame(new ExpressionBuilder(flags), groupFlags, groupFlags, capturing, captureIndex, name);
        }

        private int parseInlineFlags(int base, int groupStart)
        {
            int inlineFlags = base;
            boolean negated = false;
            boolean sawFlags = false;

            while (true) {
                if (atEnd()) {
                    throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, index - groupStart));
                }
                int c = peekByte();
                if (c == ')' || c == ':') {
                    if (negated && !sawFlags) {
                        throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, (index - groupStart) + 1));
                    }
                    break;
                }
                if (c == '-') {
                    consumeByte('-');
                    if (negated) {
                        throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, index - groupStart));
                    }
                    negated = true;
                    sawFlags = false;
                    continue;
                }
                int rune = readRune(flags);

                switch (rune) {
                    case 'i' -> inlineFlags = negated ? (inlineFlags & ~Regexp.FOLD_CASE) : (inlineFlags | Regexp.FOLD_CASE);
                    case 's' -> inlineFlags = negated ? (inlineFlags & ~Regexp.DOT_MATCHES_NEWLINE) : (inlineFlags | Regexp.DOT_MATCHES_NEWLINE);
                    case 'U' -> inlineFlags = negated ? (inlineFlags & ~Regexp.NON_GREEDY) : (inlineFlags | Regexp.NON_GREEDY);
                    // RE2 uses "OneLine" with inverted sense: -m means OneLine, +m means !OneLine.
                    case 'm' -> inlineFlags = negated ? (inlineFlags | Regexp.ONE_LINE) : (inlineFlags & ~Regexp.ONE_LINE);
                    default -> throw error(RegexpParseErrorCode.BAD_PERL_OP, Slices.wrappedBuffer(bytes, groupStart, index - groupStart));
                }
                sawFlags = true;
            }

            return inlineFlags;
        }

        private Slice parseCaptureName(int groupStart, int endDelimiter)
        {
            int nameStart = index;
            int nameEnd = index;
            while (nameEnd < end && (bytes[nameEnd] & 0xFF) != endDelimiter) {
                nameEnd++;
            }
            if (nameEnd >= end) {
                // Match upstream: error_arg is the remaining "(?P<name" / "(?<name" substring.
                throw error(RegexpParseErrorCode.BAD_NAMED_CAPTURE, Slices.wrappedBuffer(bytes, groupStart, end - groupStart));
            }

            int nameLength = nameEnd - nameStart;
            if (nameLength <= 0) {
                throw error(RegexpParseErrorCode.BAD_NAMED_CAPTURE, null);
            }

            // Validate name runes now that we know it's syntactically terminated by the delimiter.
            // Upstream converts a Latin-1 pattern to UTF-8 before parsing, so each Latin-1 byte
            // is one name character, and the name is reported in its UTF-8 form.
            index = nameStart;
            while (index < nameEnd) {
                int rune = readRune(flags);
                if (!isValidCaptureNameRune(rune)) {
                    // Match upstream: error_arg is the full "(?P<...>" / "(?<...>" capture header.
                    throw error(RegexpParseErrorCode.BAD_NAMED_CAPTURE, Slices.wrappedBuffer(bytes, groupStart, (nameEnd - groupStart) + 1));
                }
            }
            // Consume the delimiter.
            index = nameEnd + 1;
            hasCaptureNames = true;
            if ((flags & Regexp.LATIN1) != 0) {
                return Slices.utf8Slice(new String(bytes, nameStart, nameLength, StandardCharsets.ISO_8859_1));
            }
            return Slices.wrappedBuffer(bytes, nameStart, nameLength);
        }

        private static boolean isValidCaptureNameRune(int rune)
        {
            return VALID_CAPTURE_NAME.contains(rune);
        }

        private Regexp parseCharClass()
        {
            int nodeFlags = flags;
            int classStart = index;
            consumeByte('[');
            boolean negate = false;
            if (!atEnd() && peekByte() == '^') {
                consumeByte('^');
                negate = true;
            }

            CharClassBuilder characterClassBuilder = new CharClassBuilder();
            if (negate) {
                // Match upstream parse.cc: if NL can't match implicitly, pretend that
                // negated classes include a leading '\n' so that negation excludes it.
                boolean excludeNewline = ((nodeFlags & Regexp.CLASS_NEWLINE) == 0) || ((nodeFlags & Regexp.NEVER_NEWLINE) != 0);
                if (excludeNewline) {
                    characterClassBuilder.addRange('\n', '\n');
                }
            }
            boolean first = true;
            boolean closed = false;
            while (!atEnd()) {
                int nextByte = peekByte();
                if (nextByte == ']' && !first) {
                    consumeByte(']');
                    closed = true;
                    break;
                }
                // '-' is only okay unescaped as first or last in class, unless Perl extensions is enabled.
                // See upstream re2/parse.cc ParseCharClass() and parse_test.cc only_perl[].
                if (nextByte == '-' && !first && (flags & Regexp.PERL_EXTENSIONS) == 0 && !isAtClassEndAfterDash()) {
                    throw error(RegexpParseErrorCode.BAD_CHAR_RANGE, errorArgDashWithFollowingRune());
                }
                first = false;

                // Perl character classes inside [...]
                // Note: This is separate from parseEscape() since class escapes expand to ranges.
                if (nextByte == '\\' && index + 1 < end) {
                    int escapedByte = bytes[index + 1] & 0xFF;
                    CharClass group = switch (escapedByte) {
                        case 'd', 'D' -> PERL_DIGITS_CLASS;
                        case 's', 'S' -> PERL_SPACES_CLASS;
                        case 'w', 'W' -> PERL_WORD_CLASS;
                        default -> null;
                    };
                    if (group != null) {
                        if ((nodeFlags & Regexp.PERL_CLASSES) == 0) {
                            throw error(RegexpParseErrorCode.BAD_ESCAPE, null);
                        }
                        // consume '\' + escape char
                        index += 2;
                        // Pass the positive group and its sign, as upstream AddUGroup does.
                        int sign = (escapedByte == 'D' || escapedByte == 'S' || escapedByte == 'W') ? -1 : 1;
                        addGroup(characterClassBuilder, group, sign, nodeFlags, caseFolding);
                        continue;
                    }
                }

                // POSIX character classes inside [...]
                // e.g. [[:lower:]] or [[:^lower:]].
                if (tryParsePosixCharClass(nodeFlags, characterClassBuilder)) {
                    continue;
                }

                // Unicode character groups inside [...], like \p{Han} or \P{Han}. As in upstream, a
                // \p or \P with nothing after it is an ordinary class escape, and an invalid one.
                if (nextByte == '\\' && index + 2 < end) {
                    int escapedByte = bytes[index + 1] & 0xFF;
                    if (escapedByte == 'p' || escapedByte == 'P') {
                        if ((nodeFlags & Regexp.UNICODE_GROUPS) == 0) {
                            throw error(RegexpParseErrorCode.BAD_ESCAPE, null);
                        }
                        // consume '\\' + 'p'/'P'
                        index += 2;
                        parseUnicodeGroupInto(characterClassBuilder, (escapedByte == 'P') ? -1 : 1, nodeFlags, index - 2);
                        continue;
                    }
                }

                int low = parseClassAtomRune(nodeFlags);
                int high = low;

                if (!atEnd() && peekByte() == '-' && lookaheadIsRangeEnd()) {
                    consumeByte('-');
                    high = parseClassAtomRune(nodeFlags);
                    if (high < low) {
                        throw error(RegexpParseErrorCode.BAD_CHAR_RANGE, null);
                    }
                }

                // For explicit singletons/ranges, do not implicitly filter '\n' out.
                characterClassBuilder.addRangeFlags(low, high, nodeFlags | Regexp.CLASS_NEWLINE, caseFolding);
            }

            if (!closed) {
                throw error(RegexpParseErrorCode.MISSING_BRACKET, Slices.wrappedBuffer(bytes, classStart, end - classStart));
            }

            if (negate) {
                characterClassBuilder.negate();
                characterClassBuilder.removeAbove(Regexp.maxRune(nodeFlags));
            }
            else {
                characterClassBuilder.removeAbove(Regexp.maxRune(nodeFlags));
            }

            CharClass characterClass = characterClassBuilder.toCharClass();
            return Regexp.charClass(nodeFlags & ~Regexp.FOLD_CASE, characterClass);
        }

        private boolean isAtClassEndAfterDash()
        {
            // index points at '-'. It's OK if '-' is the last element in class: "-]" or "-<end>".
            if (index + 1 >= end) {
                return true;
            }
            return (bytes[index + 1] & 0xFF) == ']';
        }

        private Slice errorArgDashWithFollowingRune()
        {
            // Match upstream: error_arg is "-<next rune>".
            int dashIndex = index;
            int nextIndex = dashIndex + 1;
            if (nextIndex >= end) {
                return Slices.wrappedBuffer(bytes, dashIndex, 1);
            }
            long decoded = Utf8.decode(bytes, nextIndex, end);
            int width = Utf8.decodedWidth(decoded);
            if (width <= 0) {
                return Slices.wrappedBuffer(bytes, dashIndex, 1);
            }
            return Slices.wrappedBuffer(bytes, dashIndex, 1 + width);
        }

        private static CharClass buildValidCaptureNameCharClass()
        {
            CharClassBuilder captureNameClassBuilder = new CharClassBuilder();
            // As in upstream, these are added with NoParseFlags (0), so no case folding applies.
            for (String group : new String[] {"Lu", "Ll", "Lt", "Lm", "Lo", "Nl", "Mn", "Mc", "Nd", "Pc"}) {
                CharClass characterClass = lookupUnicodeGroup(group);
                if (characterClass == null) {
                    throw new IllegalStateException("missing Unicode group: " + group);
                }
                addGroup(captureNameClassBuilder, characterClass, 1, 0, CaseFolding.RE2);
            }
            return captureNameClassBuilder.toCharClass();
        }

        private boolean tryParsePosixCharClass(int parseFlags, CharClassBuilder characterClassBuilder)
        {
            if (peekByte() != '[' || index + 1 >= end || bytes[index + 1] != ':') {
                return false;
            }

            int startIndex = index;
            int searchStart = startIndex + 2;
            if (searchStart >= posixTerminatorAbsentFrom) {
                return false;
            }
            int terminatorIndex = searchStart;
            while (terminatorIndex + 1 < end && (bytes[terminatorIndex] != ':' || bytes[terminatorIndex + 1] != ']')) {
                terminatorIndex++;
            }
            if (terminatorIndex + 1 >= end) {
                posixTerminatorAbsentFrom = searchStart;
                return false;
            }

            int nameStart = searchStart;
            boolean negate = nameStart < terminatorIndex && bytes[nameStart] == '^';
            if (negate) {
                nameStart++;
            }

            String name = new String(bytes, nameStart, terminatorIndex - nameStart, StandardCharsets.US_ASCII);
            CharClass characterClass = posixCharClass(name);
            if (characterClass == null) {
                throw error(
                        RegexpParseErrorCode.BAD_CHAR_RANGE,
                        Slices.wrappedBuffer(bytes, startIndex, (terminatorIndex + 2) - startIndex));
            }
            index = terminatorIndex + 2;
            addGroup(characterClassBuilder, characterClass, negate ? -1 : 1, parseFlags, caseFolding);
            return true;
        }

        private static CharClass posixCharClass(String name)
        {
            CharClassBuilder characterClassBuilder = new CharClassBuilder();
            switch (name) {
                case "alnum" -> {
                    characterClassBuilder.addRange('0', '9');
                    characterClassBuilder.addRange('A', 'Z');
                    characterClassBuilder.addRange('a', 'z');
                }
                case "alpha" -> {
                    characterClassBuilder.addRange('A', 'Z');
                    characterClassBuilder.addRange('a', 'z');
                }
                case "blank" -> {
                    characterClassBuilder.addRange('\t', '\t');
                    characterClassBuilder.addRange(' ', ' ');
                }
                case "cntrl" -> {
                    characterClassBuilder.addRange(0x00, 0x1F);
                    characterClassBuilder.addRange(0x7F, 0x7F);
                }
                case "digit" -> characterClassBuilder.addRange('0', '9');
                case "graph" -> characterClassBuilder.addRange('!', '~');
                case "lower" -> characterClassBuilder.addRange('a', 'z');
                case "print" -> characterClassBuilder.addRange(' ', '~');
                case "punct" -> {
                    characterClassBuilder.addRange('!', '/');
                    characterClassBuilder.addRange(':', '@');
                    characterClassBuilder.addRange('[', '`');
                    characterClassBuilder.addRange('{', '~');
                }
                case "space" -> {
                    characterClassBuilder.addRange('\t', '\r'); // \t \n \v \f \r
                    characterClassBuilder.addRange(' ', ' ');
                }
                case "upper" -> characterClassBuilder.addRange('A', 'Z');
                case "word" -> {
                    characterClassBuilder.addRange('0', '9');
                    characterClassBuilder.addRange('A', 'Z');
                    characterClassBuilder.addRange('_', '_');
                    characterClassBuilder.addRange('a', 'z');
                }
                case "xdigit" -> {
                    characterClassBuilder.addRange('0', '9');
                    characterClassBuilder.addRange('A', 'F');
                    characterClassBuilder.addRange('a', 'f');
                }
                case "ascii" -> characterClassBuilder.addRange(0x00, 0x7F);
                default -> {
                    return null;
                }
            }
            return characterClassBuilder.toCharClass();
        }

        private boolean lookaheadIsRangeEnd()
        {
            // Treat '-' as a range operator only if the following token is not ']' or end.
            if (index + 1 >= end) {
                return false;
            }
            int next = bytes[index + 1] & 0xFF;
            return next != ']';
        }

        private int parseClassAtomRune(int flags)
        {
            if (atEnd()) {
                throw error(RegexpParseErrorCode.BAD_CHAR_CLASS, null);
            }
            if (peekByte() == '\\') {
                int sequenceStart = index;
                consumeByte('\\');
                if (atEnd()) {
                    throw error(RegexpParseErrorCode.TRAILING_BACKSLASH, null);
                }
                int escapedByte = consumeByte();
                // Mirror upstream ParseEscape() behavior: accept escapes for known sequences,
                // accept escaped non-alnum ASCII as itself, otherwise error.
                return switch (escapedByte) {
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    case 'f' -> '\f';
                    case 'v' -> 0x0B;
                    case 'a' -> 0x07;
                    case 'x' -> parseHexEscape(flags, sequenceStart);
                    case '0', '1', '2', '3', '4', '5', '6', '7' -> parseOctalEscape(escapedByte, flags, sequenceStart);
                    default -> {
                        if (escapedByte < 0x80 && !Character.isLetterOrDigit((char) escapedByte)) {
                            yield escapedByte;
                        }
                        int width = runeByteWidthAt(index - 1);
                        int length = 1 + (width > 0 ? width : 1);
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, length));
                    }
                };
            }
            return readRune(flags);
        }

        private Regexp parseEscape()
        {
            if (atEnd()) {
                throw error(RegexpParseErrorCode.TRAILING_BACKSLASH, null);
            }
            int sequenceStart = index - 1; // the backslash was already consumed by the caller
            int escapedByte = consumeByte();
            return switch (escapedByte) {
                case 'A' -> {
                    if ((flags & Regexp.PERL_EXTENSIONS) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield Regexp.beginText(flags);
                }
                case 'z' -> {
                    if ((flags & Regexp.PERL_EXTENSIONS) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield Regexp.endText(flags);
                }
                case 'C' -> {
                    if ((flags & Regexp.PERL_EXTENSIONS) == 0 || !anyByteEscape) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield Regexp.anyByte(flags);
                }
                case 'b' -> {
                    if ((flags & Regexp.PERL_WORD_BOUNDARY) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield Regexp.wordBoundary(flags);
                }
                case 'B' -> {
                    if ((flags & Regexp.PERL_WORD_BOUNDARY) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield Regexp.noWordBoundary(flags);
                }
                case 'd' -> {
                    if ((flags & Regexp.PERL_CLASSES) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield perlDigits(flags, false);
                }
                case 'D' -> {
                    if ((flags & Regexp.PERL_CLASSES) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield perlDigits(flags, true);
                }
                case 's' -> {
                    if ((flags & Regexp.PERL_CLASSES) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield perlSpaces(flags, false);
                }
                case 'S' -> {
                    if ((flags & Regexp.PERL_CLASSES) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield perlSpaces(flags, true);
                }
                case 'w' -> {
                    if ((flags & Regexp.PERL_CLASSES) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield perlWord(flags, false);
                }
                case 'W' -> {
                    if ((flags & Regexp.PERL_CLASSES) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    yield perlWord(flags, true);
                }
                case 'p', 'P' -> {
                    if ((flags & Regexp.UNICODE_GROUPS) == 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    if (atEnd()) {
                        // Upstream reads an empty group name after a \p or \P that ends the pattern.
                        throw error(RegexpParseErrorCode.BAD_CHAR_RANGE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    CharClassBuilder characterClassBuilder = new CharClassBuilder();
                    parseUnicodeGroupInto(characterClassBuilder, (escapedByte == 'P') ? -1 : 1, flags, index - 2);
                    characterClassBuilder.removeAbove(Regexp.maxRune(flags));
                    yield Regexp.charClass(flags & ~Regexp.FOLD_CASE, characterClassBuilder.toCharClass());
                }
                case 'Q', 'E' -> throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                case 'n' -> literalFromRune('\n');
                case 'r' -> literalFromRune('\r');
                case 't' -> literalFromRune('\t');
                case 'f' -> literalFromRune('\f');
                case 'v' -> literalFromRune(0x0B);
                case 'a' -> literalFromRune(0x07);
                case 'x' -> literalFromRune(parseHexEscape(flags, sequenceStart));
                case '0', '1', '2', '3', '4', '5', '6', '7' -> literalFromRune(parseOctalEscape(escapedByte, flags, sequenceStart));
                default -> {
                    if (escapedByte < 0x80 && !Character.isLetterOrDigit((char) escapedByte)) {
                        yield literalFromRune(escapedByte);
                    }
                    int width = runeByteWidthAt(index - 1);
                    int length = 1 + (width > 0 ? width : 1);
                    throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, length));
                }
            };
        }

        private void parseUnicodeGroupInto(CharClassBuilder characterClassBuilder, int sign, int parseFlags, int sequenceStart)
        {
            // Supports \pL and \p{...}. Only a braced name takes a leading '^' to invert; a bare
            // \p^ names the unknown group ^.
            if (!atEnd() && peekByte() == '{') {
                consumeByte('{');
                int nameStart = index;
                while (!atEnd() && peekByte() != '}') {
                    consumeByte();
                }
                if (atEnd() || consumeByte() != '}') {
                    throw error(RegexpParseErrorCode.BAD_CHAR_RANGE, Slices.wrappedBuffer(bytes, sequenceStart, end - sequenceStart));
                }
                int nameEnd = index - 1;

                if (nameEnd > nameStart && (bytes[nameStart] & 0xFF) == '^') {
                    sign = -sign;
                    nameStart++;
                }

                String name = new String(bytes, nameStart, nameEnd - nameStart, StandardCharsets.UTF_8);
                CharClass group;
                if (extendedUnicodeProperties) {
                    // As RustRegexpParser splits it: `!=` first, then the first `:`, then the first `=`.
                    int separator = name.indexOf("!=");
                    if (separator >= 0) {
                        sign = -sign;
                        group = RustUnicodeProperties.resolveValue(name.substring(0, separator), name.substring(separator + 2), true).charClass();
                    }
                    else {
                        separator = name.indexOf(':');
                        if (separator < 0) {
                            separator = name.indexOf('=');
                        }
                        group = separator >= 0
                                ? RustUnicodeProperties.resolveValue(name.substring(0, separator), name.substring(separator + 1), true).charClass()
                                : RustUnicodeProperties.resolveName(name, true).charClass();
                    }
                }
                else {
                    group = lookupUnicodeGroup(name);
                }
                if (group == null) {
                    throw error(RegexpParseErrorCode.BAD_CHAR_RANGE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                }
                addGroup(characterClassBuilder, group, sign, parseFlags, caseFolding);
                return;
            }

            int nameStart = index;
            readRune(parseFlags);

            String name = new String(bytes, nameStart, index - nameStart, StandardCharsets.UTF_8);
            CharClass group = extendedUnicodeProperties ? RustUnicodeProperties.resolveName(name, true).charClass() : lookupUnicodeGroup(name);
            if (group == null) {
                throw error(RegexpParseErrorCode.BAD_CHAR_RANGE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
            }
            addGroup(characterClassBuilder, group, sign, parseFlags, caseFolding);
        }

        // Upstream RE2's make_unicode_groups.py makes a group of every General_Category value in
        // UnicodeData.txt, of the union of each major class, such as L for Lu, Ll, Lt, Lm, and Lo,
        // and of every script in Scripts.txt under its long name, and parse.cc adds Any. Lookup is
        // an exact, case-sensitive name match. Unassigned code points are in no category, so there
        // is no Cn group, and C is only Cc, Cf, Co, and Cs.
        private static CharClass lookupUnicodeGroup(String name)
        {
            if (name.equals("Any")) {
                return UnicodeGroups.any();
            }
            if (name.length() == 1) {
                return UnicodeGroups.majorClass(name.charAt(0));
            }
            if (name.length() == 2) {
                CharClass category = UnicodeGroups.generalCategories(List.of(name));
                if (category != null) {
                    return category;
                }
            }
            return UnicodeGroups.script(name);
        }

        private Regexp perlDigits(int flags, boolean negate)
        {
            if (!negate) {
                return Regexp.charClass(flags & ~Regexp.FOLD_CASE, PERL_DIGITS_CLASS);
            }
            return perlCharClass(flags, negate, PERL_DIGITS_CLASS);
        }

        private Regexp perlSpaces(int flags, boolean negate)
        {
            return perlCharClass(flags, negate, PERL_SPACES_CLASS);
        }

        private Regexp perlWord(int flags, boolean negate)
        {
            return perlCharClass(flags, negate, PERL_WORD_CLASS);
        }

        private Regexp perlCharClass(int flags, boolean negate, CharClass group)
        {
            CharClassBuilder characterClassBuilder = new CharClassBuilder();
            addGroup(characterClassBuilder, group, negate ? -1 : 1, flags, caseFolding);
            characterClassBuilder.removeAbove(Regexp.maxRune(flags));
            return Regexp.charClass(flags & ~Regexp.FOLD_CASE, characterClassBuilder.toCharClass());
        }

        private static CharClass buildPerlDigitsCharClass()
        {
            CharClassBuilder characterClassBuilder = new CharClassBuilder();
            characterClassBuilder.addRange('0', '9');
            return characterClassBuilder.toCharClass();
        }

        private static CharClass buildPerlSpacesCharClass()
        {
            CharClassBuilder characterClassBuilder = new CharClassBuilder();
            characterClassBuilder.addRange(' ', ' ');
            characterClassBuilder.addRange('\t', '\t');
            characterClassBuilder.addRange('\n', '\n');
            characterClassBuilder.addRange('\r', '\r');
            characterClassBuilder.addRange('\f', '\f');
            return characterClassBuilder.toCharClass();
        }

        private static CharClass buildPerlWordCharClass()
        {
            CharClassBuilder characterClassBuilder = new CharClassBuilder();
            characterClassBuilder.addRange('0', '9');
            characterClassBuilder.addRange('A', 'Z');
            characterClassBuilder.addRange('a', 'z');
            characterClassBuilder.addRange('_', '_');
            return characterClassBuilder.toCharClass();
        }

        private int parseHexEscape(int flags, int sequenceStart)
        {
            // Supports \xNN and \x{...} with any number of hex digits (>= 1).
            int runeMax = Regexp.maxRune(flags);

            if (!atEnd() && peekByte() == '{') {
                consumeByte('{');
                int value = 0;
                int digits = 0;
                while (!atEnd() && peekByte() != '}') {
                    int rune = readRune(flags);
                    int digitValue = decodeHexDigit(rune);
                    if (digitValue < 0) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                    digits++;
                    value = (value << 4) | digitValue;
                    if (value > runeMax) {
                        throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                    }
                }
                if (digits == 0 || atEnd() || consumeByte() != '}') {
                    throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                }
                return value;
            }

            // \xNN
            if (atEnd()) {
                throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
            }
            int firstRune = readRune(flags);
            if (atEnd()) {
                throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
            }
            int secondRune = readRune(flags);
            int firstDigit = decodeHexDigit(firstRune);
            int secondDigit = decodeHexDigit(secondRune);
            if (firstDigit < 0 || secondDigit < 0) {
                throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
            }
            int value = (firstDigit << 4) | secondDigit;
            if (value > runeMax) {
                throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
            }
            return value;
        }

        private int parseOctalEscape(int firstDigit, int flags, int sequenceStart)
        {
            // A single non-zero octal digit would be a backreference (unsupported here),
            // so require at least one more octal digit for '1'..'7'.
            if (firstDigit != '0') {
                if (atEnd() || peekByte() < '0' || peekByte() > '7') {
                    throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
                }
            }

            int runeMax = Regexp.maxRune(flags);
            int code = firstDigit - '0';
            for (int i = 0; i < 2; i++) {
                if (atEnd()) {
                    break;
                }
                int c = peekByte();
                if (c < '0' || c > '7') {
                    break;
                }
                consumeByte();
                code = (code * 8) + (c - '0');
            }
            if (code > runeMax) {
                throw error(RegexpParseErrorCode.BAD_ESCAPE, Slices.wrappedBuffer(bytes, sequenceStart, index - sequenceStart));
            }
            return code;
        }

        private Regexp parseLiteral()
        {
            int rune = readRune(flags);
            return literalFromRune(rune);
        }

        private Regexp literalFromRune(int rune)
        {
            // Under case folding, expand into a character class and then rely on
            // parse canonicalization (simplifyForParse) to rewrite [Aa] back
            // into a FoldCase literal where possible.
            if ((flags & Regexp.FOLD_CASE) != 0) {
                if ((flags & Regexp.LATIN1) != 0) {
                    if (('A' <= rune && rune <= 'Z') || ('a' <= rune && rune <= 'z')) {
                        CharClassBuilder characterClassBuilder = new CharClassBuilder();
                        addFoldedRangeLatin1(characterClassBuilder, rune, rune);
                        return Regexp.charClass(flags & ~Regexp.FOLD_CASE, characterClassBuilder.toCharClass());
                    }
                }
                else if (caseFolding.cycleFoldRune(rune) != rune) {
                    CharClassBuilder characterClassBuilder = new CharClassBuilder();
                    int initialRune = rune;
                    do {
                        if ((flags & Regexp.NEVER_NEWLINE) == 0 || rune != '\n') {
                            characterClassBuilder.addRange(rune, rune);
                        }
                        rune = caseFolding.cycleFoldRune(rune);
                    }
                    while (rune != initialRune);
                    return Regexp.charClass(flags & ~Regexp.FOLD_CASE, characterClassBuilder.toCharClass());
                }
            }

            // Exclude newline if applicable.
            if (((flags & Regexp.NEVER_NEWLINE) != 0) && rune == '\n') {
                return Regexp.noMatch(flags);
            }

            return Regexp.literal(flags, rune);
        }

        private int readRune(int flags)
        {
            if ((flags & Regexp.LATIN1) != 0) {
                return consumeByte() & 0xFF;
            }

            long decoded = Utf8.decode(bytes, index, end);
            int width = Utf8.decodedWidth(decoded);
            if (width == 0) {
                throw error(RegexpParseErrorCode.BAD_UTF8, null);
            }
            int codePoint = Utf8.decodedCodePoint(decoded);
            if (width == 1 && codePoint == Utf8.RUNE_ERROR && (bytes[index] & 0xFF) >= 0x80) {
                throw error(RegexpParseErrorCode.BAD_UTF8, null);
            }
            index += width;
            return codePoint;
        }

        private int parseDecimal()
        {
            if (atEnd()) {
                throw error(RegexpParseErrorCode.REPEAT_ARGUMENT, null);
            }

            // Match upstream RE2: reject leading zeros (e.g., "01", "02")
            // but allow single "0"
            int firstDigit = peekByte();
            if (firstDigit < '0' || firstDigit > '9') {
                throw error(RegexpParseErrorCode.REPEAT_ARGUMENT, null);
            }
            if (firstDigit == '0') {
                consumeByte();
                // Check if there's another digit following - that would be a leading zero
                if (!atEnd()) {
                    int next = peekByte();
                    if (next >= '0' && next <= '9') {
                        throw error(RegexpParseErrorCode.REPEAT_ARGUMENT, null);
                    }
                }
                return 0;
            }

            int value = 0;
            boolean overflow = false;
            while (!atEnd()) {
                int nextByte = peekByte();
                if (nextByte < '0' || nextByte > '9') {
                    break;
                }
                consumeByte();
                if (!overflow) {
                    value = value * 10 + (nextByte - '0');
                    if (value > MAX_REPEAT) {
                        overflow = true;
                    }
                }
            }

            return value;
        }

        private int peekByte()
        {
            return bytes[index] & 0xFF;
        }

        private int consumeByte()
        {
            if (atEnd()) {
                return -1;
            }
            return bytes[index++] & 0xFF;
        }

        private void consumeByte(int expected)
        {
            int got = consumeByte();
            if (got != expected) {
                throw error(RegexpParseErrorCode.INTERNAL_ERROR, null);
            }
        }
    }
}
