// SPDX-License-Identifier: MIT
// KWin: the test pattern window (title "artemis-testsrc") full screen on Vibepollo's virtual display (Virtual-N)
function place(w) {
    if (!w || !w.caption || w.caption.indexOf("artemis-testsrc") < 0) return;
    var screens = workspace.screens;
    for (var i = 0; i < screens.length; i++) {
        if (screens[i].name.indexOf("Virtual") === 0) {
            workspace.sendClientToScreen(w, screens[i]);
            w.fullScreen = true;
            w.keepAbove = true;
            return;
        }
    }
}
workspace.windowAdded.connect(place);
var all = workspace.windowList();
for (var j = 0; j < all.length; j++) place(all[j]);
