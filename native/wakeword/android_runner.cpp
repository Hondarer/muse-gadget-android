// Compile the upstream runner once, exposing its detector only to the JNI bridge.
// Keeping this accessor here avoids copying the opaque runner's layout.
#include "ww_runner_espnn.cpp"

extern "C" ww_detector_t *muse_ww_detector(ww_runner_t *runner) {
    return &runner->detector;
}
