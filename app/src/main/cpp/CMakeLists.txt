cmake_minimum_required(VERSION 3.22.1)

project(aharou_sigpipe CXX)

# 只做一件事：在 spawn 线程上临时解除 SIGPIPE 阻塞，让 execve 出来的子进程不再继承该掩码。
# 不引第三方库、不链 STL，保持这个 .so 尽可能小、尽可能不容易被构建环境拖累。
add_library(aharou-sigpipe SHARED sigpipe.cpp)

target_compile_options(aharou-sigpipe PRIVATE -Os -fvisibility=hidden -Wall -Wextra)

# 只用到 libc 与 pthread（bionic 里二者同库），不额外 link 任何东西。
