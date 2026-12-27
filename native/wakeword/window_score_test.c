// Host test: link this file against the same upstream ww_detector.c as the JNI.
#include <assert.h>
#include "window_score.h"

int main(void) {
    const int trace[] = {0, 0, 0, 0, 0, 5, 18, 68, 32, 18, 4, 0};
    for (int level = 0; level <= 3; level++) {
        ww_detector_t d;
        ww_detector_init(&d, level == 3 ? WW_SENSITIVITY_HIGH : (ww_sensitivity_t)level);
        if (level == 3) d.cutoff = 0.10f;
        float peak = 0.0f;
        int hits = 0;
        for (unsigned i = 0; i < sizeof(trace) / sizeof(trace[0]); i++) {
            const float p = trace[i] / 256.f;
            const float mean = muse_window_score(&d, p);
            const bool fired = ww_detector_push(&d, p);
            assert(fired == (mean > d.cutoff));
            if (mean > peak) peak = mean;
            hits += fired;
        }
        assert(peak == 141.f / 1280 && hits == (level == 3));
        if (hits) assert(muse_window_score(&d, 1.f) == 0.f);
        const float cutoff = d.cutoff;
        ww_detector_reset(&d);
        assert(d.cutoff == cutoff);
        for (int i = 0; i < 4; ++i) {
            assert(muse_window_score(&d, 1.f) == 0.f);
            assert(!ww_detector_push(&d, 1.f));
        }
        assert(muse_window_score(&d, 1.f) == 1.f);
        assert(ww_detector_push(&d, 1.f));
    }
}
