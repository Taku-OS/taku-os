// SPDX-License-Identifier: Apache-2.0
#include <stdlib.h>
#include <unistd.h>

int main(void) {
    const char* app_process = "/system/bin/app_process";
    char* const arguments[] = {
        "/system/bin/app_process", "/system/bin", "org.agentos.lab.PhoneTextInput", "web", NULL,
    };
    // Use the ROM's broker jar and a fixed entry point. The input and result travel
    // over inherited pipes, so the helper does not need access to broker storage.
    if (setenv("CLASSPATH", "/system_ext/framework/agentos-task-broker.jar", 1) != 0) {
        return 1;
    }
    execv(app_process, arguments);
    return 1;
}
