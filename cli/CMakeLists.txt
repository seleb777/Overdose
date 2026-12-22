add_executable(overdose_cli
    main.cpp
)

target_link_libraries(overdose_cli PRIVATE overdose_core)

if(MSVC)
    target_compile_options(overdose_cli PRIVATE /W4)
else()
    target_compile_options(overdose_cli PRIVATE -Wall -Wextra -Wpedantic)
endif()
