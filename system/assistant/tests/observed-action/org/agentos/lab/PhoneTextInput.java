package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.locks.ReentrantLock;

final class PhoneTextInput {
    static final ReentrantLock AUTOMATION_LOCK = new ReentrantLock();

    static void enter(int display, String value) throws IOException {
        ObservedActionTest.check(display == 7 && AUTOMATION_LOCK.isHeldByCurrentThread(), "locked Unicode input on assigned display");
        ObservedActionTest.enteredText = value;
        ObservedActionTest.injected();
    }
}
