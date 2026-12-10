cmake_minimum_required(VERSION 3.22.1)
project(agentpty LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_library(agentpty SHARED pty.cpp)
target_link_options(agentpty PRIVATE "-Wl,-z,max-page-size=16384")
