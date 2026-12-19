package com.rabbit.sleepguard;

import com.rabbit.sleepguard.IHandsCallback;

/** Exposed by the separate 兔酱帮手 app; only callers signed with the same key may bind. */
interface IHands {
    /** True while the helper's accessibility service is connected by the system. */
    boolean connected();
    /** Runs PhoneOperator steps (same JSON as the server sends) and reads the screen once. */
    oneway void steps(String stepsJson, boolean image, IHandsCallback callback);
    /** Stops the current batch after its current step. */
    oneway void cancel();
}
