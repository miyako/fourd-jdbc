# Builds the JNI library of one platform. Gradle calls this, see core/build.gradle.kts.
#
#   -DJAVA_HOME=DIR         a JDK, for its jni.h only
#   -DOPENSSL_ROOT_DIR=DIR  a prefix with static libraries
#   -DSANITIZE=ON           AddressSanitizer and UndefinedBehaviorSanitizer
cmake_minimum_required(VERSION 3.20)
if(MSVC OR WIN32)
  set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded$<$<CONFIG:Debug>:Debug>")
endif()
project(fourd_jdbc LANGUAGES C)

option(SANITIZE "Build with ASan and UBSan" OFF)
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
  set(CMAKE_BUILD_TYPE RelWithDebInfo)
endif()
if(SANITIZE)
  add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer)
  add_link_options(-fsanitize=address,undefined)
endif()

set(OPENSSL_USE_STATIC_LIBS TRUE)
set(OPENSSL_MSVC_STATIC_RT TRUE)
set(FOURD_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(CMAKE_C_VISIBILITY_PRESET hidden)
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../third_party/SQLlib_4D sqllib EXCLUDE_FROM_ALL)

add_library(fourd_jdbc MODULE internals.c jni.c reply.c socket.c)
set_target_properties(fourd_jdbc PROPERTIES C_STANDARD 99 C_EXTENSIONS ON)

if(NOT JAVA_HOME)
  set(JAVA_HOME "$ENV{JAVA_HOME}")
endif()
if(APPLE)
  set(JNI_PLATFORM darwin)
elseif(WIN32)
  set(JNI_PLATFORM win32)
else()
  set(JNI_PLATFORM linux)
endif()
if(NOT EXISTS "${JAVA_HOME}/include/${JNI_PLATFORM}/jni_md.h")
  message(FATAL_ERROR "JAVA_HOME (${JAVA_HOME}) is not a JDK for this system")
endif()
target_include_directories(fourd_jdbc SYSTEM PRIVATE
  "${JAVA_HOME}/include" "${JAVA_HOME}/include/${JNI_PLATFORM}")
target_include_directories(fourd_jdbc PRIVATE ../third_party/SQLlib_4D/lib4d_sql)
target_link_libraries(fourd_jdbc PRIVATE fourd_static)

# Only what the JVM looks up is visible, so that nothing clashes with another
# OpenSSL in the process.
if(MSVC)
  target_compile_options(fourd_jdbc PRIVATE /W3)
  target_compile_definitions(fourd_jdbc PRIVATE _CRT_SECURE_NO_WARNINGS)
  target_link_libraries(fourd_jdbc PRIVATE crypt32 ws2_32)
  set_target_properties(fourd_jdbc PROPERTIES SUFFIX .dll)
else()
  target_compile_options(fourd_jdbc PRIVATE -Wall -Wextra)
  if(APPLE)
    set_target_properties(fourd_jdbc PROPERTIES SUFFIX .dylib)
    target_link_options(fourd_jdbc PRIVATE
      "LINKER:-exported_symbol,_JNI_OnLoad" "LINKER:-exported_symbol,_Java_*" LINKER:-dead_strip)
  else()
    target_link_options(fourd_jdbc PRIVATE
      "LINKER:--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map" LINKER:-z,nodelete LINKER:-z,noexecstack
      LINKER:--no-undefined)
    target_link_libraries(fourd_jdbc PRIVATE ${CMAKE_DL_LIBS})
    set_property(TARGET fourd_jdbc APPEND PROPERTY LINK_DEPENDS ${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
  endif()
endif()
