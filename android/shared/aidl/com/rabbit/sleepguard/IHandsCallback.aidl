package com.rabbit.sleepguard;

/** Results of one batch; ui is null when the batch was dropped or the helper is not connected. */
oneway interface IHandsCallback {
    void finish(String resultsJson, String uiJson, String jpegBase64);
}
