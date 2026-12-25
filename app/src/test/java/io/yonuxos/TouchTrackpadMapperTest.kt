package io.yonuxos.x11

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchTrackpadMapperTest {

    @Test
    fun mapsSingleDoubleTripleFingerTaps() {
        val mapper = TouchTrackpadMapper(mode = TouchTrackpadMapper.InputMode.DIRECT_TOUCH)

        // 1-finger tap -> left button (1)
        mapper.onDown(100f, 120f, 1)
        val left = mapper.onUp(101f, 120f) as TouchTrackpadMapper.PointerAction.Click
        assertEquals(1, left.button)

        // 2-finger tap -> right button (3)
        mapper.onDown(100f, 120f, 1)
        mapper.onPointerDown(2)
        val right = mapper.onUp(101f, 120f) as TouchTrackpadMapper.PointerAction.Click
        assertEquals(3, right.button)

        // 3-finger tap -> middle button (2)
        mapper.onDown(100f, 120f, 1)
        mapper.onPointerDown(3)
        val mid = mapper.onUp(100f, 120f) as TouchTrackpadMapper.PointerAction.Click
        assertEquals(2, mid.button)
    }

    @Test
    fun mapsTwoFingerDragToScroll() {
        val mapper = TouchTrackpadMapper(mode = TouchTrackpadMapper.InputMode.TRACKPAD)
        mapper.onDown(200f, 200f, 1)
        mapper.onPointerDown(2)
        val action = mapper.onMove(200f, 260f, 2)
        assertTrue(action is TouchTrackpadMapper.PointerAction.Scroll)
        val scroll = action as TouchTrackpadMapper.PointerAction.Scroll
        assertEquals(60f, scroll.dy, 0.01f)
    }
}
