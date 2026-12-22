add_executable(overdose_tests
    test_core.cpp
)

target_link_libraries(overdose_tests PRIVATE overdose_core)

if(MSVC)
    target_compile_options(overdose_tests PRIVATE /W4)
else()
    target_compile_options(overdose_tests PRIVATE -Wall -Wextra -Wpedantic)
endif()

add_test(NAME overdose_core_tests COMMAND overdose_tests)
