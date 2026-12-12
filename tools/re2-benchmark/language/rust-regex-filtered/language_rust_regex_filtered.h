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

// The C interface of src/lib.rs and an owner for its built collection.

#include <cstddef>
#include <string>
#include <string_view>
#include <sys/types.h>
#include <vector>

extern "C" {
struct LanguageRustRegexFiltered;

bool language_rust_regex_filtered_valid_utf8(const char* data, size_t length);
LanguageRustRegexFiltered* language_rust_regex_filtered_build(const char* const* rules, const size_t* lengths,
                                                              size_t count, char** error);
void language_rust_regex_filtered_free(LanguageRustRegexFiltered* regexes);
void language_rust_regex_filtered_free_error(char* error);
size_t language_rust_regex_filtered_max_groups(const LanguageRustRegexFiltered* regexes);
ssize_t language_rust_regex_filtered_parse(const LanguageRustRegexFiltered* regexes, const char* data, size_t length,
                                           size_t* spans, size_t* groups);
}

namespace {
class RustRegexFiltered {
public:
    explicit RustRegexFiltered(const std::vector<std::string>& rules) {
        std::vector<const char*> data;
        std::vector<size_t> lengths;
        for (const std::string& rule : rules) {
            data.push_back(rule.data());
            lengths.push_back(rule.size());
        }
        regexes_ = language_rust_regex_filtered_build(data.data(), lengths.data(), rules.size(), &error_);
    }
    ~RustRegexFiltered() {
        if (regexes_ != nullptr) language_rust_regex_filtered_free(regexes_);
        if (error_ != nullptr) language_rust_regex_filtered_free_error(error_);
    }
    RustRegexFiltered(const RustRegexFiltered&) = delete;
    RustRegexFiltered& operator=(const RustRegexFiltered&) = delete;

    bool ok() const { return regexes_ != nullptr; }
    std::string error() const { return error_; }
    const LanguageRustRegexFiltered* get() const { return regexes_; }

private:
    char* error_ = nullptr;
    LanguageRustRegexFiltered* regexes_ = nullptr;
};

bool valid_utf8(std::string_view text) { return language_rust_regex_filtered_valid_utf8(text.data(), text.size()); }
} // namespace
