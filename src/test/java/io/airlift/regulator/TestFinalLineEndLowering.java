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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TestFinalLineEndLowering
{
    private static final int FLAGS = Regexp.LIKE_PERL | Regexp.FINAL_LINE_END;

    @Test
    public void testLowersTerminalFinalLineEnds()
    {
        Regexp terminal = Regexp.concat(FLAGS, List.of(Regexp.literal(FLAGS, 'a'), Regexp.endText(FLAGS)));
        Regexp lowered = FinalLineEndLowering.lowerTerminalFinalLineEnds(terminal);
        assertThat(lowered.child(0)).isSameAs(terminal.child(0));
        assertOptionalFinalLineFeedAndExactEnd(lowered.child(1));

        // Every alternative ends at its own final-line end, the first through a capture.
        Regexp first = Regexp.capture(FLAGS, Regexp.endText(FLAGS), 1, null);
        Regexp second = Regexp.concat(FLAGS, List.of(Regexp.literal(FLAGS, 'a'), Regexp.endText(FLAGS)));
        Regexp alternate = FinalLineEndLowering.lowerTerminalFinalLineEnds(Regexp.alternate(FLAGS, List.of(first, second)));
        assertOptionalFinalLineFeedAndExactEnd(alternate.child(0).child(0));
        assertOptionalFinalLineFeedAndExactEnd(alternate.child(1).child(1));
    }

    @Test
    public void testRefusesMatchesThatEndElsewhere()
    {
        Regexp finalLineEnd = Regexp.endText(FLAGS);
        Regexp literal = Regexp.literal(FLAGS, 'a');
        // A match that ends after the final-line end, at an alternative without one, or with one
        // left inside a repetition.
        Regexp endsAfter = Regexp.concat(FLAGS, List.of(finalLineEnd, Regexp.literal(FLAGS, '\n')));
        assertThat(FinalLineEndLowering.lowerTerminalFinalLineEnds(endsAfter)).isNull();
        Regexp endsElsewhere = Regexp.alternate(FLAGS, List.of(Regexp.concat(FLAGS, List.of(literal, finalLineEnd)), literal));
        assertThat(FinalLineEndLowering.lowerTerminalFinalLineEnds(endsElsewhere)).isNull();
        Regexp repeated = Regexp.plus(FLAGS, Regexp.concat(FLAGS, List.of(literal, finalLineEnd)));
        assertThat(FinalLineEndLowering.lowerTerminalFinalLineEnds(Regexp.concat(FLAGS, List.of(repeated, finalLineEnd)))).isNull();
    }

    @Test
    public void testDeepCaptureTreeIsStackSafe()
    {
        int captureCount = 20_000;
        Regexp regexp = Regexp.endText(FLAGS);
        for (int capture = 1; capture <= captureCount; capture++) {
            regexp = Regexp.capture(FLAGS, regexp, capture, null);
        }

        Regexp lowered = FinalLineEndLowering.lowerTerminalFinalLineEnds(regexp);
        for (int capture = 0; capture < captureCount; capture++) {
            assertThat(lowered.op()).isEqualTo(RegexpOp.CAPTURE);
            lowered = lowered.child(0);
        }
        assertOptionalFinalLineFeedAndExactEnd(lowered);
    }

    private static void assertOptionalFinalLineFeedAndExactEnd(Regexp regexp)
    {
        assertThat(regexp.op()).isEqualTo(RegexpOp.CONCAT);
        assertThat(regexp.child(0).op()).isEqualTo(RegexpOp.QUEST);
        assertThat(regexp.child(0).child(0).op()).isEqualTo(RegexpOp.LITERAL);
        assertThat(regexp.child(0).child(0).rune()).isEqualTo('\n');
        assertThat(regexp.child(1).op()).isEqualTo(RegexpOp.END_TEXT);
        assertThat(regexp.child(1).parseFlags() & Regexp.FINAL_LINE_END).isZero();
    }
}
