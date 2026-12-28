#!/usr/bin/env python3
"""The comparison itself: faults planted into the pictures of tests/ref are found, and a listed difference hides no other.

  python3 tools/shots/shots_tests.py
"""
import tempfile
import unittest
from pathlib import Path

import numpy as np
from PIL import Image

import expected
import shots


class Planted(unittest.TestCase):
    def new(self, name, change):
        """What shots.py would say of the reference with `change` made to it."""
        a = np.array(Image.open(shots.REF / f"{name}.png").convert("RGBA"))
        a = change(a)
        with tempfile.TemporaryDirectory() as d:
            file = Path(d) / "x.png"
            Image.fromarray(a).save(file)
            return shots.judge(shots.differences(name, file, shots.REF / f"{name}.png"), set())[0]

    @staticmethod
    def wipe(x0, y0, x1, y1):
        def f(a):
            a[y0:y1, x0:x1] = a[y0, x0]
            return a
        return f

    @staticmethod
    def tint(x0, y0, x1, y1, by):
        def f(a):
            a[y0:y1, x0:x1, :3] = np.clip(a[y0:y1, x0:x1, :3].astype(int) + by, 0, 255)
            return a
        return f

    @staticmethod
    def move(x0, y0, x1, y1, by):
        """To the right."""
        def f(a):
            part = a[y0:y1, x0:x1].copy()
            a[y0:y1, x0:x1] = a[y0, x0]
            a[y0:y1, x0 + by:x1 + by] = part
            return a
        return f

    def test_the_same_is_alike(self):
        for name in ("tray/page_settings_light", "pill/idle_dark", "pill-timeline/error_t0080", "pill-timeline/copied_t0400"):
            self.assertEqual(self.new(name, lambda a: a), [], name)

    def test_boxes_and_colours(self):
        name = "tray/page_settings-hotkeys_light"
        box = (58, 313, 766, 389)
        self.assertEqual(self.new(name, self.move(*box, 2)), [])
        self.assertTrue(self.new(name, self.move(*box, 4)))
        self.assertEqual(self.new("pill/idle_dark", self.tint(300, 130, 416, 240, 2)), [])
        self.assertTrue(self.new("pill/idle_dark", self.tint(300, 130, 416, 240, 6)))

    def test_the_shadow_of_a_knob_hides_nothing_else_at_the_right_edge(self):
        self.assertTrue(self.new("tray/page_settings_light", self.wipe(735, 262, 760, 290)), "a chevron is gone")
        self.assertTrue(self.new("tray/page_settings-preferences_light", self.wipe(690, 440, 768, 482)), "a switch is gone")

    def test_a_question_that_has_moved_is_compared_there(self):
        def lower(a):
            """The page is higher, and the question 68 further down, as in this app."""
            down = expected.MOVED[0][2]
            out = np.concatenate([a, np.repeat(a[-1:], 2 * down, axis=0)])
            out[210 + down:498 + down, 80:744] = a[210:498, 80:744]
            return out
        name = "tray/page_confirm_light"
        self.assertEqual(self.new(name, lower), [])
        self.assertTrue(self.new(name, lambda a: self.tint(540, 475, 716, 530, -8)(lower(a))), "Delete is darker")
        self.assertTrue(self.new(name, lambda a: self.wipe(116, 320, 352, 350)(lower(a))), "the title is gone")

    def test_what_is_at_rest_is_compared_whole(self):
        for name, box in (("pill-timeline/copied_t0400", (290, 70, 400, 105)), ("pill-timeline/recording_t0600", (208, 158, 252, 202))):
            self.assertTrue(self.new(name, self.wipe(*box)), name)

    def test_the_outer_edge_counts_while_it_moves(self):
        self.assertTrue(self.new("pill-timeline/cancel_t0120", lambda a: np.roll(a, -9, axis=1)))


if __name__ == "__main__":
    unittest.main()
