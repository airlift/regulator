cmake_minimum_required(VERSION 3.20)
project(re2_benchmark_dependencies LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}")
set(ABSL_PROPAGATE_CXX_STD ON)
set(BENCHMARK_ENABLE_TESTING OFF)
set(BENCHMARK_ENABLE_INSTALL OFF)
set(RE2_INSTALL OFF)

add_subdirectory("${ABSL_DIR}" abseil-cpp)
add_subdirectory("${BENCHMARK_DIR}" benchmark)
add_subdirectory("${RE2_DIR}" re2)

# The null engine has its own translation unit, so a runner's optimizer cannot see through it.
add_executable(language_benchmark language/language_benchmark.cc language/language_null.cc)
target_link_libraries(language_benchmark PRIVATE re2::re2 benchmark::benchmark)

add_executable(language_bulk_benchmark language/language_bulk_benchmark.cc)
target_link_libraries(language_bulk_benchmark PRIVATE re2::re2 benchmark::benchmark)

# The uap-core application rows: a section's rules in one FilteredRE2.
add_executable(language_uap_benchmark language/language_uap_benchmark.cc)
target_link_libraries(language_uap_benchmark PRIVATE re2::re2 benchmark::benchmark)

# A runner over a stand-in engine that tests the lifecycle harness's own checks.
add_executable(language_harness_test language/language_harness_test.cc)
target_link_libraries(language_harness_test PRIVATE benchmark::benchmark)

# The Rust comparators are pinned crates as static libraries, each built by
# Cargo from its lock file with no flags beyond its release profile: the regex
# crate, and regex-filtered over it in a crate of its own, so adding it moves
# none of the code the other Rust runners time.
find_program(CARGO_EXECUTABLE cargo)
if(CARGO_EXECUTABLE)
    get_filename_component(CARGO_DIRECTORY "${CARGO_EXECUTABLE}" DIRECTORY)
    find_program(RUSTC_EXECUTABLE rustc HINTS "${CARGO_DIRECTORY}" NO_DEFAULT_PATH)
    # Cargo runs on every build and decides itself whether the library is fresh,
    # after a check that rejects any environment or configuration that would
    # change its release profile. Run from the crate so rustup selects its
    # pinned toolchain. Cargo restores a cached library with its old timestamp,
    # so touching it makes every build relink the runners against the library
    # Cargo just chose. Sets <library>_PATH to the library the target builds.
    function(add_rust_library crate library)
        set(crate_directory "${CMAKE_CURRENT_SOURCE_DIR}/language/${crate}")
        set(target_directory "${CMAKE_BINARY_DIR}/${crate}")
        set(path "${target_directory}/release/${CMAKE_STATIC_LIBRARY_PREFIX}${library}${CMAKE_STATIC_LIBRARY_SUFFIX}")
        add_custom_target(${library}
            COMMAND python3 "${CMAKE_CURRENT_SOURCE_DIR}/language/native_build.py" --check-cargo-environment "${crate_directory}"
            COMMAND "${CMAKE_COMMAND}" -E env "CARGO_TARGET_DIR=${target_directory}" "RUSTC=${RUSTC_EXECUTABLE}"
                    "CARGO_ENCODED_RUSTFLAGS=" "${CARGO_EXECUTABLE}" build --release --locked
            COMMAND "${CMAKE_COMMAND}" -E touch_nocreate "${path}"
            BYPRODUCTS "${path}"
            WORKING_DIRECTORY "${crate_directory}"
            VERBATIM)
        set(${library}_PATH "${path}" PARENT_SCOPE)
    endfunction()
    add_rust_library(rust-regex language_rust_regex)
    add_rust_library(rust-regex-filtered language_rust_regex_filtered)
    # The system libraries rustc reports for the crate's standard library. On
    # macOS they are all libSystem, which the compiler driver already links.
    if(NOT APPLE)
        set(RUST_REGEX_SYSTEM_LIBRARIES gcc_s util rt pthread m dl c)
    endif()

    foreach(target language_rust_benchmark language_rust_bulk_benchmark)
        add_executable(${target} language/${target}.cc)
        add_dependencies(${target} language_rust_regex)
        target_link_libraries(${target} PRIVATE "${language_rust_regex_PATH}" benchmark::benchmark ${RUST_REGEX_SYSTEM_LIBRARIES})
    endforeach()
    target_sources(language_rust_benchmark PRIVATE language/language_null.cc)

    add_executable(language_rust_uap_benchmark language/language_rust_uap_benchmark.cc)
    add_dependencies(language_rust_uap_benchmark language_rust_regex_filtered)
    target_link_libraries(language_rust_uap_benchmark PRIVATE "${language_rust_regex_filtered_PATH}" benchmark::benchmark
        ${RUST_REGEX_SYSTEM_LIBRARIES})
endif()
