# Artemis Handheld: menu design

The menus are used on 7" and 6" AMOLED handhelds, at arm's length, mostly with a d-pad and face
buttons. The job of the menu is to get from launch to a running game in as few presses as possible,
and to say plainly whether each PC is ready.

## Tokens

| Name | Hex | Use |
|---|---|---|
| Black | `#000000` | Background. On OLED this is pixels off: less power, nothing to burn in. |
| Basalt | `#15171C` | Tiles and header buttons |
| Ridge | `#2A2E37` | Outlines, pressed state, button glyphs |
| Earthshine | `#E8EEF9` | Primary text |
| Dust | `#8B93A3` | Secondary text, offline state |
| Halo | `#9CC3FF` | Focus ring only: where the controller is pointing |
| Ready | `#6FD3A6` | "Ready to stream", "Running" |
| Attention | `#F2C46D` | "Needs pairing" |

Type: Atkinson Hyperlegible Next (SIL OFL 1.1), built for legibility. Scale 13 / 16 / 21 / 30 sp.

## Principles

- The one bold element is the halo: a 3 dp ring plus a 5 % lift on the selected tile. Nothing else
  glows or moves on its own.
- Status in words, not just icons: "Ready to stream", "Needs pairing", "Offline", "Checking…".
- Game titles always sit under the poster, so art never hides the name.
- A hint bar says what A, X and B do on this screen. X (or Y) opens the options menu that touch users
  reach with a long press.
- Menus dim after 90 s without input (AMOLED burn-in); the next input only wakes the screen.

## Previews

`./gradlew testNonRoot_gameDebugUnitTest --tests com.limelight.ui.HandheldPreviewTest` renders the
host list, empty state and game grid to `app/build/hh-previews/*.png` with synthetic content.
