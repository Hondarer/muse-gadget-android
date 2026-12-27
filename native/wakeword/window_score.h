#pragma once

#include "ww_detector.h"

// The score hook runs immediately before ww_detector_push overwrites head.
// Read the same window, including the sample that triggers a wake and clears it.
static inline float muse_window_score(const ww_detector_t *d, float probability) {
    if (d->count < WW_DETECTOR_WINDOW - 1 || d->refractory > 0) return 0.0f;
    float sum = 0.0f;
    for (int i = 0; i < WW_DETECTOR_WINDOW; ++i) {
        sum += i == d->head ? probability : d->probs[i];
    }
    return sum / WW_DETECTOR_WINDOW;
}
