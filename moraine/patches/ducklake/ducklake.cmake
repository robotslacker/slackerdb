include(FetchContent)
find_package(Git REQUIRED)

# The patched DuckLake moraine bundles: fetched at the pin for this DuckDB
# and patched here, unless `DUCKLAKE_PATCH_SOURCE` names a checkout already
# prepared and verified against the series, as `cargo xtask` supplies.
if(DEFINED DUCKLAKE_PATCH_SOURCE AND NOT DUCKLAKE_PATCH_SOURCE STREQUAL "")
    set(moraine_patched_ducklake_SOURCE_DIR "${DUCKLAKE_PATCH_SOURCE}")
else()
    # Every entry line, whatever the release is called: a prerelease carries
    # a suffix the digits of a patch release do not, and matching on those
    # digits left its pin unselectable. `check-pins` holds the file to one
    # pin per supported release.
    file(STRINGS "${CMAKE_CURRENT_LIST_DIR}/source-pins" DUCKLAKE_SOURCE_PINS
        REGEX "^v[0-9]")
    set(DUCKLAKE_SOURCE_COMMIT "")
    foreach(PIN IN LISTS DUCKLAKE_SOURCE_PINS)
        string(REPLACE " " ";" PIN_FIELDS "${PIN}")
        list(GET PIN_FIELDS 0 PIN_DUCKDB_VERSION)
        list(GET PIN_FIELDS 1 PIN_DUCKLAKE_COMMIT)
        if(PIN_DUCKDB_VERSION STREQUAL DUCKDB_VERSION)
            set(DUCKLAKE_SOURCE_COMMIT "${PIN_DUCKLAKE_COMMIT}")
        endif()
    endforeach()

    if(DUCKLAKE_SOURCE_COMMIT STREQUAL "")
        message(FATAL_ERROR "No patched DuckLake source pin for DuckDB ${DUCKDB_VERSION}")
    endif()

    FetchContent_Declare(moraine_patched_ducklake
        GIT_REPOSITORY https://github.com/duckdb/ducklake.git
        GIT_TAG ${DUCKLAKE_SOURCE_COMMIT}
        PATCH_COMMAND
            ${GIT_EXECUTABLE} apply
            ${CMAKE_CURRENT_LIST_DIR}/0012-perf-scope-table-statistics-reads.patch
            ${CMAKE_CURRENT_LIST_DIR}/0013-feat-authorize-orphan-deletion-before-removing-files.patch
            ${CMAKE_CURRENT_LIST_DIR}/0014-fix-ordered-copy-for-duckdb-2.0.patch
    )
    FetchContent_GetProperties(moraine_patched_ducklake)
    if(NOT moraine_patched_ducklake_POPULATED)
        FetchContent_Populate(moraine_patched_ducklake)
    endif()

endif()

# Built as its own static extension and linked into moraine's loadable, which
# registers it from its entry point; never linked into DuckDB itself.
set(MORAINE_DUCKLAKE_SOURCE_DIR "${moraine_patched_ducklake_SOURCE_DIR}"
    CACHE INTERNAL "The patched DuckLake source moraine bundles")
# Nothing is linked into DuckDB unless `duckdb_extension_statically_link`
# names it, so not naming it is what keeps this out of the CLI binary.
duckdb_extension_load(ducklake
    SOURCE_DIR ${moraine_patched_ducklake_SOURCE_DIR}
)
