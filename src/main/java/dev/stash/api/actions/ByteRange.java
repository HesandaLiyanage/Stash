package dev.stash.api.actions;

import dev.stash.api.error.S3Exception;

public record ByteRange(long first,long last) {
    public long length() { return last-first+1; }
    public static ByteRange parse(String range,long size) {
        if (range==null) return new ByteRange(0,size-1);
        if (range.matches("bytes=[0-9]*-[0-9]*")) {
            String[] sides = range.substring(6).split("-",2);
            try {
                long first = sides[0].isEmpty() ? Math.max(0,size-Long.parseLong(sides[1])) : Long.parseLong(sides[0]);
                long last = sides[0].isEmpty() || sides[1].isEmpty() ? size-1 : Math.min(size-1,Long.parseLong(sides[1]));
                if (first<=last) return new ByteRange(first,last);
            } catch (NumberFormatException invalid) {
                throw invalidRange();
            }
        }
        throw invalidRange();
    }

    private static S3Exception invalidRange() {
        return new S3Exception(416,"InvalidRange","The requested range is not satisfiable.");
    }
}
