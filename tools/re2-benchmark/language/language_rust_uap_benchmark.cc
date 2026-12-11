// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

#include "language_uap_harness.h"
#include "rust-regex-filtered/language_rust_regex_filtered.h"

#include <cstdint>

namespace {
struct RustEngine {
    static RustRegexFiltered build(const std::vector<std::string>& rules) { return RustRegexFiltered(rules); }

    // The crate matches only text, so check every rule and text before any timing.
    static void check(const std::vector<Rule>& rules, const std::vector<std::string>& texts) {
        for (size_t rule = 0; rule < rules.size(); ++rule) {
            if (!valid_utf8(rules[rule].regex)) {
                throw std::runtime_error("rule " + std::to_string(rule) + " is not UTF-8");
            }
        }
        for (size_t text = 0; text < texts.size(); ++text) {
            if (!valid_utf8(texts[text])) throw std::runtime_error("text " + std::to_string(text) + " is not UTF-8");
        }
    }

    // The start and end offsets of each group the crate writes, sized for the rule with the most groups.
    using Scratch = std::vector<size_t>;

    static Scratch scratch(const RustRegexFiltered& matcher) {
        return Scratch(2 * max_groups(matcher));
    }

    static size_t max_groups(const RustRegexFiltered& matcher) {
        return language_rust_regex_filtered_max_groups(matcher.get());
    }

    static int64_t parse(const RustRegexFiltered& matcher, Scratch& spans, std::string_view text,
            std::vector<std::string_view>& groups, size_t& count) {
        ssize_t rule = language_rust_regex_filtered_parse(matcher.get(), text.data(), text.size(), spans.data(), &count);
        if (rule < 0) return -1;
        for (size_t group = 0; group < count; ++group) {
            size_t start = spans[2 * group];
            groups[group] = start == SIZE_MAX ? std::string_view() : text.substr(start, spans[2 * group + 1] - start);
        }
        return rule;
    }
};
} // namespace

int main(int argc, char** argv) {
    return run<RustEngine>(argc, argv, "language_rust_uap_benchmark");
}
