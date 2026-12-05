#pragma once

#include <cstdint>
#include <string>

namespace nx::plat {

std::string live_env(const char* name, const char* fallback = "");
void live_set(const char* name, const char* value);
uint32_t live_version();

}  // namespace nx::plat
