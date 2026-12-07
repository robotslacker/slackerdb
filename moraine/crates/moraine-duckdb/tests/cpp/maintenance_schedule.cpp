#include "duckdb.hpp"

#include <chrono>
#include <filesystem>
#include <iostream>
#include <stdexcept>
#include <thread>

using namespace duckdb;

static unique_ptr<QueryResult> Query(Connection &connection, const std::string &sql) {
	auto result = connection.Query(sql);
	if (result->HasError()) {
		throw std::runtime_error(sql + ": " + result->GetError());
	}
	return result;
}

// The timer certifies its configured kind and revisits a quiet lake.
int main(int argc, char **argv) {
	const auto directory =
	    std::filesystem::temp_directory_path() /
	    ("moraine-maintenance-schedule-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
	try {
		if (argc != 2) {
			throw std::runtime_error("usage: maintenance-schedule-test <extension>");
		}
		{
			DBConfig config;
			config.SetOptionByName("allow_unsigned_extensions", Value(true));
			DuckDB database(nullptr, &config);
			Connection connection(database);
			Query(connection, "SET threads=1; LOAD " + SQLString::ToString(argv[1]) + "; ATTACH " +
			                      SQLString::ToString("ducklake:moraine:" + (directory / "store").string()) +
			                      " AS lake (DATA_PATH " + SQLString::ToString((directory / "data").string()) +
			                      ", META_MAINTENANCE_KIND 'routine', META_MAINTENANCE_INTERVAL 1)");
			int64_t first = 0;
			bool repeated = false;
			auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(15);
			while (std::chrono::steady_clock::now() < deadline) {
				auto row =
				    Query(
				        connection,
				        "SELECT epoch_us(completed_at) FROM moraine_maintenance_progress('lake') WHERE kind='routine'")
				        ->Fetch();
				if (row && row->size() > 0) {
					auto completed = row->GetValue(0, 0).GetValue<int64_t>();
					if (first == 0) {
						first = completed;
					} else if (completed > first) {
						repeated = true;
						break;
					}
				}
				std::this_thread::sleep_for(std::chrono::milliseconds(100));
			}
			if (!repeated) {
				throw std::runtime_error("the classified timer did not revisit a quiet lake");
			}
			Query(connection, "DETACH lake");
		}
		std::filesystem::remove_all(directory);
		std::cout << "Shared maintenance timer checks passed\n";
		return 0;
	} catch (const std::exception &error) {
		std::cerr << error.what() << '\n';
		std::error_code ignored;
		std::filesystem::remove_all(directory, ignored);
		return 1;
	}
}
