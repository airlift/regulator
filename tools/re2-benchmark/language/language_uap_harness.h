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

#pragma once

// uap-core application harness shared by the native comparators. It reads the files
// UapCoreNativeInputs writes, a section's rules and a corpus's texts, and runs one
// operation of a language page: a parse operation parses every text of its corpus with
// the section's rules, and a build operation builds the section's matcher from its rules.
//
// An engine adapter supplies build, which builds the matcher of a section's regular
// expressions in rule order (returning a matcher with ok() and error()); check, which
// rejects rules or texts the engine cannot accept; max_groups, the most groups, the whole
// match included, of any rule; scratch, per-matcher search state allocated outside timing;
// and parse, which finds the first rule, in rule order, whose expression finds a match
// anywhere in the text, writes that match's groups, the whole match first and a view with
// a null data() for a group that did not participate, and returns the rule, or -1 when no
// rule matches. The harness fills the result fields from the groups through the rule's
// replacements, as UapCoreNativeInputs describes, so every engine does that work alike, and
// writes them to storage every parse of a pass reuses, as the Java rows do: a field whose
// non-empty replacement names no group refers to a constant prepared with its hash when the
// parser is built, and any other field is copied into its own buffer.
//
// One benchmark iteration of a parse operation is one in-order pass over every text of the
// corpus, folding each parse into a checksum sunk by DoNotOptimize; one iteration of a build
// operation builds the section's parser once. Either way an iteration is one operation of the
// row, as one JMH invocation is, so every operation reports an inputs_per_iteration counter of 1.

#include <benchmark/benchmark.h>

#include <cstdint>
#include <fstream>
#include <iostream>
#include <optional>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

namespace {
std::string decode_hex(std::string_view text) {
    if (text.size() % 2 != 0) throw std::runtime_error("odd hex input");
    auto digit = [](char c) -> unsigned {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        throw std::runtime_error("invalid hex input");
    };
    std::string result;
    for (size_t i = 0; i < text.size(); i += 2) {
        result.push_back(static_cast<char>(digit(text[i]) * 16 + digit(text[i + 1])));
    }
    return result;
}

std::string encode_hex(std::string_view value) {
    const char* digits = "0123456789abcdef";
    std::string result;
    for (unsigned char c : value) {
        result += digits[c >> 4];
        result += digits[c & 15];
    }
    return result;
}

// A rule's regular expression and its replacement for each result field, none where the rule has none.
struct Rule {
    std::string regex;
    std::vector<std::optional<std::string>> replacements;
};

// One operation of a language page: its name, the number of result fields of its section, and whether it parses
// a corpus or builds the section's matcher.
struct Operation {
    std::string name;
    size_t fields;
    bool parses;
};

Operation find_operation(const std::string& name) {
    for (const Operation& operation : {Operation{"browser-parse", 4, true}, Operation{"os-parse", 5, true},
                 Operation{"os-parse-ua", 5, true}, Operation{"browser-build", 4, false}, Operation{"os-build", 5, false}}) {
        if (operation.name == name) return operation;
    }
    throw std::runtime_error("unknown uap-core operation: " + name);
}

std::vector<std::string> read_lines(const std::string& path) {
    std::ifstream input(path, std::ios::binary);
    if (!input) throw std::runtime_error("cannot open " + path);
    std::vector<std::string> lines;
    std::string line;
    while (std::getline(input, line)) lines.push_back(line);
    // getline also stops on a read error, which must not pass for the end of the file.
    if (!input.eof()) throw std::runtime_error("cannot read " + path);
    if (lines.empty()) throw std::runtime_error("empty " + path);
    return lines;
}

// Reads each line of a file with `read`, naming the file and the line in any error it throws.
template <typename Value, typename Read>
std::vector<Value> read_values(const std::string& path, Read read) {
    std::vector<Value> values;
    std::vector<std::string> lines = read_lines(path);
    for (size_t line = 0; line < lines.size(); ++line) {
        try {
            values.push_back(read(lines[line]));
        }
        catch (const std::exception& e) {
            throw std::runtime_error(path + ":" + std::to_string(line + 1) + ": " + e.what());
        }
    }
    return values;
}

// Reads a rules file, checking that every rule has a replacement column for each of the section's fields.
std::vector<Rule> read_rules(const std::string& path, size_t fields) {
    return read_values<Rule>(path, [fields](const std::string& line) {
        std::vector<std::string_view> columns;
        size_t start = 0;
        while (true) {
            size_t end = line.find('\t', start);
            columns.emplace_back(std::string_view(line).substr(start, end - start));
            if (end == std::string::npos) break;
            start = end + 1;
        }
        if (columns.size() != fields + 1) {
            throw std::runtime_error(std::to_string(columns.size()) + " columns, not the regex and "
                    + std::to_string(fields) + " replacements");
        }
        Rule rule{decode_hex(columns[0]), {}};
        for (size_t column = 1; column < columns.size(); ++column) {
            if (columns[column] == "-") rule.replacements.emplace_back();
            else rule.replacements.emplace_back(decode_hex(columns[column]));
        }
        return rule;
    });
}

std::vector<std::string> read_texts(const std::string& path) {
    return read_values<std::string>(path, [](const std::string& line) { return decode_hex(line); });
}

// A field whose replacement names no group: its text and the hash of its bytes.
struct Constant {
    std::string text;
    uint64_t hash;
};

Constant constant(std::string text) {
    uint64_t hash = 0;
    for (unsigned char byte : text) hash = hash * 31 + byte;
    return {std::move(text), hash};
}

// How each rule fills each result field, prepared from the rules' replacements when the parser is built: a non-empty
// replacement that names no group is a constant; any other field is a template of the bytes it appends, a literal
// byte as itself and a group n as -n. A field without a replacement is the template of group i + 1, and an empty
// replacement the empty template, always absent.
struct Fields {
    Fields(const std::vector<Rule>& rules, size_t count) : no_match_family(constant("Other")) {
        for (const Rule& rule : rules) {
            std::vector<std::optional<Constant>>& rule_constants = constants.emplace_back(count);
            std::vector<std::vector<int>>& rule_templates = templates.emplace_back(count);
            for (size_t field = 0; field < count; ++field) {
                const std::optional<std::string>& replacement = rule.replacements[field];
                if (!replacement) {
                    rule_templates[field].push_back(-static_cast<int>(field + 1));
                    continue;
                }
                // A $ and a digit are ASCII, so they never sit inside a multibyte UTF-8 sequence.
                std::vector<int>& units = rule_templates[field];
                bool names_group = false;
                for (size_t index = 0; index < replacement->size(); ++index) {
                    char character = (*replacement)[index];
                    char next = index + 1 < replacement->size() ? (*replacement)[index + 1] : 0;
                    if (character == '$' && next >= '1' && next <= '9') {
                        units.push_back(-(next - '0'));
                        names_group = true;
                        ++index;
                    }
                    else {
                        units.push_back(static_cast<unsigned char>(character));
                    }
                }
                if (!names_group && !replacement->empty()) {
                    units.clear();
                    rule_constants[field] = constant(*replacement);
                }
            }
        }
    }

    Constant no_match_family;
    std::vector<std::vector<std::optional<Constant>>> constants;
    std::vector<std::vector<std::vector<int>>> templates;
};

// The parse of one text in storage every parse of a pass reuses: the winning rule, or -1, and for each result field
// either its constant or its buffer, which keeps its capacity from parse to parse. A field with no constant and an
// empty buffer is absent.
struct Parse {
    int64_t rule = -1;
    std::vector<const Constant*> constants;
    std::vector<std::string> buffers;
};

// The text of group `index`, or a view with a null data() when the rule has no such group or it did not participate.
std::string_view group(const std::vector<std::string_view>& groups, size_t count, size_t index) {
    return index < count ? groups[index] : std::string_view();
}

// Writes the parse of a match of `rule`, whose `count` groups, the whole match first, are in `groups`: field i is
// the rule's replacement for it with each $1 to $9 replaced by that group's text, or else the text of group i + 1.
// With no winner, the family is Other and every other field is absent.
void resolve(const Fields& fields, int64_t winner, const std::vector<std::string_view>& groups, size_t count,
        Parse& parse) {
    parse.rule = winner;
    for (size_t field = 0; field < parse.buffers.size(); ++field) {
        parse.buffers[field].clear();
        parse.constants[field] = nullptr;
    }
    if (winner < 0) {
        parse.constants[0] = &fields.no_match_family;
        return;
    }
    for (size_t field = 0; field < parse.buffers.size(); ++field) {
        const std::optional<Constant>& constant = fields.constants[winner][field];
        if (constant) {
            parse.constants[field] = &*constant;
            continue;
        }
        std::string& value = parse.buffers[field];
        for (int unit : fields.templates[winner][field]) {
            if (unit >= 0) {
                value.push_back(static_cast<char>(unit));
                continue;
            }
            std::string_view text = group(groups, count, static_cast<size_t>(-unit));
            if (text.data() != nullptr) value.append(text);
        }
    }
}

// Folds a parse into a pass's checksum as checksum * 31 + value for the rule and then each field: a constant's hash,
// prepared when the parser was built, a copied field's hash computed over its buffer, or 0 when absent, as the Java
// rows fold theirs.
uint64_t fold(uint64_t checksum, const Parse& parse) {
    checksum = checksum * 31 + static_cast<uint64_t>(parse.rule);
    for (size_t field = 0; field < parse.buffers.size(); ++field) {
        uint64_t hash = 0;
        if (parse.constants[field] != nullptr) {
            hash = parse.constants[field]->hash;
        }
        else {
            for (unsigned char byte : parse.buffers[field]) hash = hash * 31 + byte;
        }
        checksum = checksum * 31 + hash;
    }
    return checksum;
}

// Returns the canonical line of a parse: the rule, then each field as the hex of its bytes or - when absent,
// tab-separated, as UapCoreNativeInputs writes the expected lines.
std::string canonical_line(const Parse& parse) {
    std::string line = std::to_string(parse.rule);
    for (size_t field = 0; field < parse.buffers.size(); ++field) {
        const std::string& value = parse.constants[field] != nullptr ? parse.constants[field]->text : parse.buffers[field];
        line += '\t';
        line += value.empty() ? "-" : encode_hex(value);
    }
    return line;
}

std::vector<std::string> regexes(const std::vector<Rule>& rules) {
    std::vector<std::string> regexes;
    for (const Rule& rule : rules) regexes.push_back(rule.regex);
    return regexes;
}

// The state one pass reads and writes: the engine's scratch, room for any rule's groups, and the parse.
template <typename Engine, typename Matcher>
struct Pass {
    explicit Pass(const Matcher& matcher, size_t fields)
            : scratch(Engine::scratch(matcher)), groups(Engine::max_groups(matcher)) {
        parse.constants.resize(fields);
        parse.buffers.resize(fields);
    }

    // Parses every text in order and returns the fold of every parse; trace, when set, receives each canonical line.
    uint64_t run(const Matcher& matcher, const Fields& fields, const std::vector<std::string_view>& texts,
            std::vector<std::string>* trace) {
        uint64_t checksum = 0;
        for (std::string_view text : texts) {
            size_t count = 0;
            int64_t winner = Engine::parse(matcher, scratch, text, groups, count);
            resolve(fields, winner, groups, count, parse);
            checksum = fold(checksum, parse);
            if (trace != nullptr) trace->push_back(canonical_line(parse));
        }
        return checksum;
    }

    typename Engine::Scratch scratch;
    std::vector<std::string_view> groups;
    Parse parse;
};

// Prints a parse operation's canonical line for each text, after checking that two passes over the corpus with one
// matcher give the same lines, so reused state that goes wrong on the second pass is rejected; for a build
// operation, builds the matcher and prints "built".
template <typename Engine>
void verify(const Operation& operation, const std::vector<Rule>& rules, const std::vector<std::string>& texts) {
    std::cerr << "phase=build\n";
    auto matcher = Engine::build(regexes(rules));
    if (!matcher.ok()) throw std::runtime_error(matcher.error());
    const Fields fields(rules, operation.fields);
    if (!operation.parses) {
        std::cout << "built\n";
        return;
    }
    std::cerr << "phase=execution\n";
    const std::vector<std::string_view> views(texts.begin(), texts.end());
    Pass<Engine, decltype(matcher)> pass(matcher, operation.fields);
    std::vector<std::string> first;
    std::vector<std::string> second;
    pass.run(matcher, fields, views, &first);
    pass.run(matcher, fields, views, &second);
    for (size_t text = 0; text < first.size(); ++text) {
        if (first[text] != second[text]) {
            throw std::runtime_error("the second pass parses text " + std::to_string(text) + " as " + second[text]
                    + ", not " + first[text]);
        }
    }
    for (const std::string& line : first) std::cout << line << '\n';
}

template <typename Engine>
void measure(benchmark::State& state, const Operation& operation, const std::vector<Rule>& rules,
        const std::vector<std::string>& texts) {
    const std::vector<std::string> section = regexes(rules);
    auto matcher = Engine::build(section);
    if (!matcher.ok()) { state.SkipWithError(matcher.error().c_str()); return; }
    if (!operation.parses) {
        for (auto _ : state) {
            auto built = Engine::build(section);
            Fields fields(rules, operation.fields);
            benchmark::DoNotOptimize(built);
            benchmark::DoNotOptimize(fields);
        }
    }
    else {
        const Fields fields(rules, operation.fields);
        const std::vector<std::string_view> views(texts.begin(), texts.end());
        Pass<Engine, decltype(matcher)> pass(matcher, operation.fields);
        for (auto _ : state) benchmark::DoNotOptimize(pass.run(matcher, fields, views, nullptr));
    }
    // A build and a pass are each one operation of the row.
    state.counters["inputs_per_iteration"] = 1;
}

// Runs the benchmark library over the flags from argv[first] on, behind the program name.
int run_benchmarks(int argc, char** argv, int first) {
    for (int i = first; i < argc; ++i) argv[i - first + 1] = argv[i];
    argc -= first - 1;
    benchmark::Initialize(&argc, argv);
    if (benchmark::ReportUnrecognizedArguments(argc, argv)) return 1;
    benchmark::RunSpecifiedBenchmarks();
    benchmark::Shutdown();
    return 0;
}

template <typename Engine>
int run(int argc, char** argv, const std::string& program) {
    try {
        std::string mode = argc > 1 ? argv[1] : "";
        if ((mode != "--verify-uap" || argc != 5) && (mode != "--uap" || argc < 5)) {
            throw std::runtime_error("usage: " + program + " --verify-uap <rules> <texts|-> <operation>"
                    " | --uap <rules> <texts|-> <operation> [benchmark flags]");
        }
        Operation operation = find_operation(argv[4]);
        // A build operation reads no texts, and a parse operation must.
        if ((std::string(argv[3]) == "-") == operation.parses) {
            throw std::runtime_error(operation.name + (operation.parses ? " needs texts" : " reads no texts"));
        }
        std::vector<Rule> rules = read_rules(argv[2], operation.fields);
        std::vector<std::string> texts = operation.parses ? read_texts(argv[3]) : std::vector<std::string>();
        Engine::check(rules, texts);
        if (mode == "--verify-uap") {
            verify<Engine>(operation, rules, texts);
            return 0;
        }
        // Times without verifying, because the shard runs the --verify-uap gate first.
        benchmark::RegisterBenchmark(operation.name.c_str(), [&](benchmark::State& state) {
            measure<Engine>(state, operation, rules, texts);
        });
        return run_benchmarks(argc, argv, 5);
    }
    catch (const std::exception& e) {
        std::cerr << e.what() << '\n';
        return 1;
    }
}
} // namespace
