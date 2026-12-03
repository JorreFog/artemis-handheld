package com.limelight;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class HandheldTuningTest {
    @Test public void sameRate() { assertEquals(12000, HandheldTuning.clientRefreshRateX100(120f, 120)); }
    @Test public void halfRate() { assertEquals(6000, HandheldTuning.clientRefreshRateX100(120f, 60)); }
    @Test public void ntscPanelHalf() { assertEquals(5994, HandheldTuning.clientRefreshRateX100(119.88f, 60)); }
    @Test public void ntscPanelSame() { assertEquals(11988, HandheldTuning.clientRefreshRateX100(119.88f, 120)); }
    @Test public void unrelatedRate() { assertEquals(9000, HandheldTuning.clientRefreshRateX100(144f, 90)); }
    @Test public void noPanel() { assertEquals(6000, HandheldTuning.clientRefreshRateX100(0f, 60)); }
    @Test public void slightlyOff() { assertEquals(6002, HandheldTuning.clientRefreshRateX100(60.02f, 60)); }
}
