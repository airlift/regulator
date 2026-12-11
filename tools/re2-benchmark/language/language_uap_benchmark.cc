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

#include <re2/filtered_re2.h>
#include <re2/re2.h>
#include <re2/set.h>

#include <algorithm>
#include <memory>

namespace {
// A section's rules in a FilteredRE2 with its default constructor, every rule added with default
// options, its default 8 MiB memory budget included, and the atoms it returns in an RE2::Set of
// case-insensitive literals, in atom order: the atom set RE2's Python re2.Filter builds. A parse
// takes FirstMatch, where uap-python calls AllMatches and takes the lowest rule; both find the
// first matching rule.
class Re2Filtered {
public:
    explicit Re2Filtered(const std::vector<std::string>& rules) {
        for (size_t rule = 0; rule < rules.size(); ++rule) {
            int id = -1;
            RE2::ErrorCode code = filter_.Add(rules[rule], RE2::Options(), &id);
            if (code != RE2::NoError) {
                error_ = "rule " + std::to_string(rule) + " does not compile: error " + std::to_string(code);
                return;
            }
        }
        std::vector<std::string> atoms;
        filter_.Compile(&atoms);
        RE2::Options options;
        options.set_literal(true);
        options.set_case_sensitive(false);
        set_ = std::make_unique<RE2::Set>(options, RE2::UNANCHORED);
        for (size_t atom = 0; atom < atoms.size(); ++atom) {
            std::string error;
            if (set_->Add(atoms[atom], &error) != static_cast<int>(atom)) {
                error_ = "could not add atom " + std::to_string(atom) + " to the literal set: " + error;
                return;
            }
        }
        if (!set_->Compile()) error_ = "the atom set does not compile";
    }

    bool ok() const { return error_.empty(); }
    std::string error() const { return error_; }
    const re2::FilteredRE2& filter() const { return filter_; }
    const RE2::Set& set() const { return *set_; }

private:
    re2::FilteredRE2 filter_;
    std::unique_ptr<RE2::Set> set_;
    std::string error_;
};

struct Re2Engine {
    static Re2Filtered build(const std::vector<std::string>& rules) { return Re2Filtered(rules); }

    static void check(const std::vector<Rule>&, const std::vector<std::string>&) {}

    // The atoms the set finds in a text, reused from text to text.
    using Scratch = std::vector<int>;

    static Scratch scratch(const Re2Filtered&) { return {}; }

    static size_t max_groups(const Re2Filtered& matcher) {
        int groups = 0;
        for (int rule = 0; rule < matcher.filter().NumRegexps(); ++rule) {
            groups = std::max(groups, matcher.filter().GetRE2(rule).NumberOfCapturingGroups());
        }
        return static_cast<size_t>(groups) + 1;
    }

    // The set finds the atoms in the text, FirstMatch tries the candidate rules they allow in ascending order and
    // returns the first that matches, which is the first matching rule since a rule that matches is always a
    // candidate, and that rule's RE2 then finds its groups.
    static int64_t parse(const Re2Filtered& matcher, Scratch& atoms, std::string_view text,
            std::vector<std::string_view>& groups, size_t& count) {
        RE2::Set::ErrorInfo error;
        if (!matcher.set().Match(text, &atoms, &error) && error.kind != RE2::Set::kNoError) {
            // Without its atoms, FirstMatch would try only the unfiltered rules.
            throw std::runtime_error("the atom set failed with error " + std::to_string(error.kind));
        }
        int rule = matcher.filter().FirstMatch(text, atoms);
        if (rule < 0) return -1;
        const RE2& pattern = matcher.filter().GetRE2(rule);
        count = static_cast<size_t>(pattern.NumberOfCapturingGroups()) + 1;
        if (!pattern.Match(text, 0, text.size(), RE2::UNANCHORED, groups.data(), static_cast<int>(count))) {
            throw std::runtime_error("the first matching rule does not match");
        }
        return rule;
    }
};
} // namespace

int main(int argc, char** argv) {
    return run<Re2Engine>(argc, argv, "language_uap_benchmark");
}
