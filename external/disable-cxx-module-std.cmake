# Included before nested project() calls, before language/compiler module detection.
# CMake 4.5 uses this metadata path to discover import-std support. An empty value
# triggers compiler auto-discovery (the host GCC metadata is wrong for Android).
# Point to a deliberately absent file so CMake treats import-std as unavailable.
if(CMAKE_VERSION VERSION_GREATER_EQUAL "4.5")
  set(_aevix_no_stdlib_modules_json "${CMAKE_BINARY_DIR}/aevix-no-stdlib-modules.json")
  set(CMAKE_CXX_STDLIB_MODULES_JSON "${_aevix_no_stdlib_modules_json}" CACHE FILEPATH "" FORCE)
  set(CMAKE_CXX_STDLIB_MODULES_JSON "${_aevix_no_stdlib_modules_json}")
elseif(CMAKE_VERSION VERSION_GREATER_EQUAL "3.30")
  set(CMAKE_CXX_MODULE_STD OFF)
  set(CMAKE_CXX_MODULE_STD OFF CACHE BOOL "" FORCE)
endif()
