cmake_minimum_required(VERSION 3.5)

set(TARGET_NAME moraine)
project(${TARGET_NAME} CXX)

# Build the moraine Rust core (crates/moraine-duckdb) as a static library and
# expose it as the CMake target `moraine-duckdb`. Corrosion forwards the
# crate's native link requirements (frameworks, system libs) to consumers.
include(FetchContent)
FetchContent_Declare(
    Corrosion
    GIT_REPOSITORY https://github.com/corrosion-rs/corrosion.git
    GIT_TAG v0.5.1
)
FetchContent_MakeAvailable(Corrosion)

# A wrapping crate may supply the static library instead: one that links
# this core with pieces kept outside this repository and exports
# `moraine_enterprise_init`, which the entry point calls on load. Its cargo
# lib must be named `moraine_duckdb_enterprise`.
set(MORAINE_ENTERPRISE_MANIFEST "" CACHE FILEPATH
    "Cargo manifest of a crate wrapping moraine-duckdb; empty builds the open core")
if(MORAINE_ENTERPRISE_MANIFEST)
    corrosion_import_crate(
        MANIFEST_PATH ${MORAINE_ENTERPRISE_MANIFEST}
        CRATE_TYPES staticlib
    )
    set(MORAINE_RUST_LIBRARY moraine_duckdb_enterprise-static)
else()
    corrosion_import_crate(
        MANIFEST_PATH ${CMAKE_CURRENT_SOURCE_DIR}/crates/moraine-duckdb/Cargo.toml
        CRATE_TYPES staticlib
    )
    set(MORAINE_RUST_LIBRARY moraine_duckdb-static)
endif()

set(CPP_DIR ${CMAKE_CURRENT_SOURCE_DIR}/crates/moraine-duckdb/cpp)
set(EXTENSION_SOURCES
    ${CPP_DIR}/moraine_extension.cpp
    ${CPP_DIR}/storage_extension.cpp
    ${CPP_DIR}/catalog.cpp
    ${CPP_DIR}/checkpoints.cpp
    ${CPP_DIR}/census.cpp
    ${CPP_DIR}/delete_positions.cpp
    ${CPP_DIR}/fault.cpp
    ${CPP_DIR}/settings.cpp
    ${CPP_DIR}/summary_scan.cpp
    ${CPP_DIR}/index_functions.cpp
    ${CPP_DIR}/index_ddl.cpp
    ${CPP_DIR}/index_cache.cpp
    ${CPP_DIR}/inline_tables.cpp
    ${CPP_DIR}/maintenance.cpp
    ${CPP_DIR}/metadata_manager.cpp
    ${CPP_DIR}/metadata_manager_catalog.cpp
    ${CPP_DIR}/metadata_manager_files.cpp
    ${CPP_DIR}/metadata_manager_changes.cpp
    ${CPP_DIR}/metadata_file_filters.cpp
    ${CPP_DIR}/metadata_bucket_filters.cpp
    ${CPP_DIR}/metadata_manager_mappings.cpp
    ${CPP_DIR}/metadata_manager_inline.cpp
    ${CPP_DIR}/metadata_manager_stats.cpp
    ${CPP_DIR}/metadata_manager_snapshots.cpp
    ${CPP_DIR}/metadata_manager_bounds.cpp
    ${CPP_DIR}/metadata_manager_commit.cpp
    ${CPP_DIR}/metadata_manager_ddl.cpp
    ${CPP_DIR}/metadata_manager_counts.cpp
    ${CPP_DIR}/metadata_manager_schema.cpp
    ${CPP_DIR}/metadata_tables.cpp
    ${CPP_DIR}/metadata_table_specs.cpp
    ${CPP_DIR}/migrate.cpp
    ${CPP_DIR}/move_wal.cpp
    ${CPP_DIR}/rewrite_data_path.cpp
    ${CPP_DIR}/optimizer.cpp
    ${CPP_DIR}/optimizer_predicates.cpp
    ${CPP_DIR}/raise_catalog_version.cpp
    ${CPP_DIR}/s3_secret.cpp
    ${CPP_DIR}/scan.cpp
    ${CPP_DIR}/transaction_manager.cpp
)

build_static_extension(${TARGET_NAME} ${EXTENSION_SOURCES})
build_loadable_extension(${TARGET_NAME} "-no-warnings" ${EXTENSION_SOURCES})

# Native libraries the Rust static library depends on (object_store, TLS,
# async runtime). Corrosion forwards most; these cover the macOS frameworks
# and resolver explicitly, mirroring DuckDB's own Rust-backed delta extension.
if(APPLE)
    set(RUST_PLATFORM_LIBS m c resolv
        "-framework CoreFoundation" "-framework SystemConfiguration" "-framework Security"
        "-framework IOKit")
elseif(UNIX)
    set(RUST_PLATFORM_LIBS m c resolv)
else()
    # rustls-platform-verifier reaches the Windows certificate store through
    # the Cert* APIs, which live in crypt32.
    set(RUST_PLATFORM_LIBS crypt32)
endif()

foreach(EXT_TARGET ${TARGET_NAME}_extension ${TARGET_NAME}_loadable_extension)
    # The shim uses std::optional; DuckDB itself pins the global standard to
    # C++11, so force C++17 per target (a target property overrides the
    # global CMAKE_CXX_STANDARD).
    set_target_properties(${EXT_TARGET} PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
    # Debug line information in every build, release included, and set here
    # rather than on the cmake command line so it survives whichever build
    # produces the shipped artifact. A stalled or spinning thread is
    # diagnosed from the frames beneath it, and without this the shim's
    # functions -- which are where such a thread is most likely to be --
    # cannot be named at all. Costs image size, not speed.
    # Debug info names an address; frame pointers are what let an unwinder
    # reach it. At -O3 they are omitted, so a stalled thread's innermost
    # frames stayed unreadable even once the symbols were there -- the giveaway
    # being that captures truncated at different depths rather than the same
    # one. Both, or neither is any use.
    #
    # Per target, never through `CMAKE_CXX_FLAGS`. That variable is scoped to
    # the directory rather than the target, so setting it to reach a target
    # that does not exist yet reaches every other target configured after it
    # as well -- which once meant shipping DuckDB's own debug info and a
    # 1.27 GB extension. The patched DuckLake has no symbols for that reason:
    # there is no target to attach them to at the point it is loaded.
    if(NOT MSVC)
        target_compile_options(${EXT_TARGET} PRIVATE -g -fno-omit-frame-pointer)
    endif()
    target_include_directories(${EXT_TARGET} PRIVATE ${CPP_DIR})
    # corrosion derives its target name from the cargo *lib* name
    # (underscores), not the package name, and exposes the imported static
    # library as `<lib>-static` (GLOBAL, with the cargo build dependency and
    # forwarded native libs).
    target_link_libraries(${EXT_TARGET} ${MORAINE_RUST_LIBRARY} ${RUST_PLATFORM_LIBS})
    if(MORAINE_ENTERPRISE_MANIFEST)
        target_compile_definitions(${EXT_TARGET} PRIVATE MORAINE_ENTERPRISE)
    endif()
    # The patched DuckLake rides in the same binary: its static extension
    # library (with its roaring dependency) links in, and the entry point
    # registers it before moraine.
    target_include_directories(${EXT_TARGET} PRIVATE ${MORAINE_DUCKLAKE_SOURCE_DIR}/src/include)
    target_link_libraries(${EXT_TARGET} ducklake_extension)
endforeach()
