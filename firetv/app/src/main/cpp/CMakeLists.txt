cmake_minimum_required(VERSION 3.22.1)
project(hpccndi CXX)

# The NDI SDK for Android is downloaded by firetv/scripts/fetch-ndi-sdk.sh into
# firetv/app/ndi-sdk (headers) and firetv/app/src/main/jniLibs/<abi>/libndi.so.
set(NDI_SDK_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../ndi-sdk)
set(NDI_LIB ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libndi.so)

if(NOT EXISTS ${NDI_SDK_DIR}/include/Processing.NDI.Lib.h)
    message(FATAL_ERROR "NDI SDK headers not found in ${NDI_SDK_DIR}/include. Run firetv/scripts/fetch-ndi-sdk.sh")
endif()
if(NOT EXISTS ${NDI_LIB})
    message(FATAL_ERROR "libndi.so not found at ${NDI_LIB}. Run firetv/scripts/fetch-ndi-sdk.sh")
endif()

add_library(ndi SHARED IMPORTED)
set_target_properties(ndi PROPERTIES IMPORTED_LOCATION ${NDI_LIB})

add_library(hpccndi SHARED ndi_receiver.cpp)
set_target_properties(hpccndi PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
target_include_directories(hpccndi PRIVATE ${NDI_SDK_DIR}/include)
target_link_libraries(hpccndi ndi android aaudio log)
