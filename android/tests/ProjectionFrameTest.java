package com.rabbit.sleepguard;

import java.nio.ByteBuffer;
import java.util.Arrays;

public final class ProjectionFrameTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void invalid(int w, int h, int stride, int row) {
        try {
            ProjectionFrame.pixels(ByteBuffer.allocate(16), w, h, stride, row);
            throw new AssertionError("Expected invalid plane");
        } catch (IllegalArgumentException expected) {}
    }

    public static void main(String[] args) {
        check(ProjectionFrame.dimension(1080, 2400) == 720);
        check(ProjectionFrame.dimension(2400, 2400) == 1600);
        check(ProjectionFrame.dimension(820, 1280) == 820);
        check(ProjectionFrame.dimension(1, 5000) == 1);
        byte[] expected = {1,2,3,4, 5,6,7,8, 9,10,11,12, 13,14,15,16};
        for (int padding : new int[] {0, 4, 16, 256}) {
            ByteBuffer plane = ByteBuffer.allocateDirect(17 + padding);
            plane.put((byte)99).put(expected, 0, 8);
            plane.position(9 + padding);
            plane.put(expected, 8, 8);
            plane.position(1);
            ByteBuffer packed = ProjectionFrame.pixels(plane, 2, 2, 4, 8 + padding);
            byte[] actual = new byte[16];
            packed.get(actual);
            check(Arrays.equals(expected, actual));
            check(plane.position() == 1);
        }
        invalid(1, 1, 3, 4);
        invalid(2, 2, 4, 4);
        invalid(2, 2, 4, 12);
        invalid(2, 2, 4, Integer.MAX_VALUE);
        invalid(0, 2, 4, 8);
        System.out.println("ProjectionFrame OK: scaling, padding, source offsets, invalid planes");
    }
}
