# Included by CMake immediately after a nested project() command returns.
# This runs after toolchain initialization and before the subproject creates targets.
# CMake 4.5 replaced CXX_MODULE_STD with CMAKE_CXX_STDLIB_MODULES_JSON.
# Keep LSPlant's own CXX_MODULES file sets enabled, but do not import the host
# standard library module into an Android/NDK build.
if(CMAKE_VERSION VERSION_GREATER_EQUAL "4.5")
  unset(CMAKE_CXX_STDLIB_MODULES_JSON)
  set(CMAKE_CXX_STDLIB_MODULES_JSON "" CACHE FILEPATH "" FORCE)
  set(CMAKE_CXX_STDLIB_MODULES_JSON "")
elseif(CMAKE_VERSION VERSION_GREATER_EQUAL "3.30")
  set(CMAKE_CXX_MODULE_STD OFF)
  set(CMAKE_CXX_MODULE_STD OFF CACHE BOOL "" FORCE)
endif()
