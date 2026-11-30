/*
 * SPDX-License-Identifier: MPL-2.0
 * 基于 Gaia3D/mago-3d-terrainer v1.14.2-release，已为本库同 JVM 执行改造。
 */
package com.gaia3d.terrain.tile.core;

import com.gaia3d.terrain.tile.geotiff.TileRangeIntersectionType;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@Slf4j
public class TileRange {
    private int tileDepth;
    private int minTileX;
    private int maxTileX;
    private int minTileY;
    private int maxTileY;

    /** 对闭区间矩形求并集面积，不逐一分配瓦片索引，重叠数据源只计数一次。 */
    public static long countUnion(List<TileRange> ranges) {
        var boundaries = new java.util.TreeSet<Integer>();
        for (TileRange range : ranges) {
            if (range.maxTileX < range.minTileX || range.maxTileY < range.minTileY) {
                continue;
            }
            boundaries.add(range.minTileX);
            boundaries.add(Math.addExact(range.maxTileX, 1));
        }
        long total = 0;
        Integer previous = null;
        for (int right : boundaries) {
            if (previous != null) {
                int left = previous;
                var intervals =
                        ranges.stream()
                                .filter(
                                        r ->
                                                r.minTileX <= left
                                                        && r.maxTileX >= left
                                                        && r.maxTileY >= r.minTileY)
                                .sorted(java.util.Comparator.comparingInt(TileRange::getMinTileY))
                                .toList();
                long rows = 0;
                long end = Long.MIN_VALUE;
                for (TileRange interval : intervals) {
                    long start = Math.max(interval.minTileY, end);
                    long next = (long) interval.maxTileY + 1;
                    if (next > start) {
                        rows += next - start;
                    }
                    end = Math.max(end, next);
                }
                total = Math.addExact(total, Math.multiplyExact((long) right - left, rows));
            }
            previous = right;
        }
        return total;
    }

    public void set(int tileDepth, int minTileX, int maxTileX, int minTileY, int maxTileY) {
        this.tileDepth = tileDepth;
        this.minTileX = minTileX;
        this.maxTileX = maxTileX;
        this.minTileY = minTileY;
        this.maxTileY = maxTileY;
    }

    public TileRange clone() {
        TileRange tileRange = new TileRange();
        tileRange.set(tileDepth, minTileX, maxTileX, minTileY, maxTileY);
        return tileRange;
    }

    public void translate(int translateX, int translateY) {
        this.minTileX += translateX;
        this.maxTileX += translateX;
        this.minTileY += translateY;
        this.maxTileY += translateY;

        if (this.minTileX < 0) {
            this.minTileX = 0;
        }

        if (this.minTileY < 0) {
            this.minTileY = 0;
        }
    }

    public List<TileIndices> getTileIndices(List<TileIndices> resultTileIndices) {
        if (resultTileIndices == null) {
            resultTileIndices = new ArrayList<>();
        }

        for (int y = minTileY; y <= maxTileY; y++) {
            for (int x = minTileX; x <= maxTileX; x++) {
                TileIndices tileIndices = new TileIndices();
                tileIndices.set(x, y, tileDepth);
                resultTileIndices.add(tileIndices);
            }
        }

        return resultTileIndices;
    }

    public TileRange expand(int expandTiles) {
        TileRange expandedTilesRange = new TileRange();
        expandedTilesRange.setTileDepth(tileDepth);
        int expandedMinTileX = minTileX - expandTiles;
        if (expandedMinTileX < 0) {
            expandedMinTileX = 0;
        }
        int expandedMaxTileX = maxTileX + expandTiles;
        int expandedMinTileY = minTileY - expandTiles;
        if (expandedMinTileY < 0) {
            expandedMinTileY = 0;
        }
        int expandedMaxTileY = maxTileY + expandTiles;
        expandedTilesRange.setMinTileX(expandedMinTileX);
        expandedTilesRange.setMaxTileX(expandedMaxTileX);
        expandedTilesRange.setMinTileY(expandedMinTileY);
        expandedTilesRange.setMaxTileY(expandedMaxTileY);
        return expandedTilesRange;
    }

    public TileRange expand1() {
        TileRange expandedTilesRange = new TileRange();
        expandedTilesRange.setTileDepth(tileDepth);
        int expandedMinTileX = minTileX - 1;
        if (expandedMinTileX < 0) {
            expandedMinTileX = 0;
        }
        int expandedMaxTileX = maxTileX + 1;
        int expandedMinTileY = minTileY - 1;
        if (expandedMinTileY < 0) {
            expandedMinTileY = 0;
        }
        int expandedMaxTileY = maxTileY + 1;
        expandedTilesRange.setMinTileX(expandedMinTileX);
        expandedTilesRange.setMaxTileX(expandedMaxTileX);
        expandedTilesRange.setMinTileY(expandedMinTileY);
        expandedTilesRange.setMaxTileY(expandedMaxTileY);
        return expandedTilesRange;
    }

    public boolean contains(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            return false;
        }

        if (tileRange.getMinTileX() < this.minTileX || tileRange.getMaxTileX() > this.maxTileX) {
            return false;
        }

        return tileRange.getMinTileY() >= this.minTileY && tileRange.getMaxTileY() <= this.maxTileY;
    }

    public boolean intersects(TileIndices tileIndices) {
        if (tileIndices.getL() != tileDepth) {
            return false;
        }

        if (tileIndices.getX() < minTileX || tileIndices.getX() > maxTileX) {
            return false;
        }

        return tileIndices.getY() >= minTileY && tileIndices.getY() <= maxTileY;
    }

    public boolean intersects(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            return false;
        }

        if (tileRange.getMinTileX() > this.maxTileX || tileRange.getMaxTileX() < this.minTileX) {
            return false;
        }

        return tileRange.getMinTileY() <= this.maxTileY && tileRange.getMaxTileY() >= this.minTileY;
    }

    public List<TileRange> splitTileRangeByX(int leftX, int rightX) {
        List<TileRange> resultTileRanges = new ArrayList<>();

        if (leftX >= minTileX) {
            TileRange leftTileRange = new TileRange();
            leftTileRange.set(tileDepth, minTileX, leftX, minTileY, maxTileY);
            resultTileRanges.add(leftTileRange);
        }

        if (rightX <= maxTileX) {
            TileRange rightTileRange = new TileRange();
            rightTileRange.set(tileDepth, rightX, maxTileX, minTileY, maxTileY);
            resultTileRanges.add(rightTileRange);
        }

        return resultTileRanges;
    }

    public List<TileRange> splitTileRangeByY(int bottomY, int topY) {
        List<TileRange> resultTileRanges = new ArrayList<>();

        if (bottomY >= minTileY) {
            TileRange topTileRange = new TileRange();
            topTileRange.set(tileDepth, minTileX, maxTileX, minTileY, bottomY);
            resultTileRanges.add(topTileRange);
        }

        if (topY <= maxTileY) {
            TileRange bottomTileRange = new TileRange();
            bottomTileRange.set(tileDepth, minTileX, maxTileX, topY, maxTileY);
            resultTileRanges.add(bottomTileRange);
        }

        return resultTileRanges;
    }

    public boolean intersectsXAxis(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            return false;
        }

        return tileRange.getMinTileX() <= this.maxTileX && tileRange.getMaxTileX() >= this.minTileX;
    }

    public boolean intersectsYAxis(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            return false;
        }

        return tileRange.getMinTileY() <= this.maxTileY && tileRange.getMaxTileY() >= this.minTileY;
    }

    public TileIndices getLeftDownTileIndices() {
        TileIndices tileIndices = new TileIndices();
        tileIndices.set(minTileX, minTileY, tileDepth);
        return tileIndices;
    }

    public TileIndices getRightDownTileIndices() {
        TileIndices tileIndices = new TileIndices();
        tileIndices.set(maxTileX, minTileY, tileDepth);
        return tileIndices;
    }

    public TileIndices getLeftUpTileIndices() {
        TileIndices tileIndices = new TileIndices();
        tileIndices.set(minTileX, maxTileY, tileDepth);
        return tileIndices;
    }

    public TileIndices getRightUpTileIndices() {
        TileIndices tileIndices = new TileIndices();
        tileIndices.set(maxTileX, maxTileY, tileDepth);
        return tileIndices;
    }

    public int howMuchVerticesContained(TileRange tileRange) {
        int containedVertices = 0;

        TileIndices leftDown = tileRange.getLeftDownTileIndices();
        if (this.intersects(leftDown)) {
            containedVertices++;
        }

        TileIndices rightDown = tileRange.getRightDownTileIndices();
        if (this.intersects(rightDown)) {
            containedVertices++;
        }

        TileIndices leftUp = tileRange.getLeftUpTileIndices();
        if (this.intersects(leftUp)) {
            containedVertices++;
        }

        TileIndices rightUp = tileRange.getRightUpTileIndices();
        if (this.intersects(rightUp)) {
            containedVertices++;
        }

        return containedVertices;
    }

    public TileRangeIntersectionType isFullTouching(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            return TileRangeIntersectionType.NO_INTERSECTION;
        }

        if (this.maxTileX + 1 == tileRange.getMinTileX()
                || tileRange.getMaxTileX() + 1 == this.minTileX) {

            if (this.minTileY == tileRange.getMinTileY()
                    && this.maxTileY == tileRange.getMaxTileY()) {
                return TileRangeIntersectionType.HORIZONTAL_FULL_TOUCHING;
            }

        } else if (this.maxTileY + 1 == tileRange.getMinTileY()
                || tileRange.getMaxTileY() + 1 == this.minTileY) {

            if (this.minTileX == tileRange.getMinTileX()
                    && this.maxTileX == tileRange.getMaxTileX()) {
                return TileRangeIntersectionType.VERTICAL_FULL_TOUCHING;
            }
        }

        return TileRangeIntersectionType.UNKNOWN;
    }

    public TileRangeIntersectionType getIntersectionType(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            return TileRangeIntersectionType.NO_INTERSECTION;
        }

        int AContainsB = this.howMuchVerticesContained(tileRange);
        int BContainsA = tileRange.howMuchVerticesContained(this);

        if (AContainsB == 4) {
            return TileRangeIntersectionType.A_CONTAINS_B;
        } else if (BContainsA == 4) {
            return TileRangeIntersectionType.B_CONTAINS_A;
        } else if (AContainsB == 2 && BContainsA == 0) {
            return TileRangeIntersectionType.A_CONTAINS_2_B_0;
        } else if (AContainsB == 2 && BContainsA == 1) {
            return TileRangeIntersectionType.A_CONTAINS_2_B_1;
        } else if (AContainsB == 2 && BContainsA == 2) {
            return TileRangeIntersectionType.PARTIAL_OVERLAP;
        } else if (AContainsB == 1 && BContainsA == 1) {
            return TileRangeIntersectionType.A_CONTAINS_1_B_1;
        } else if (BContainsA == 2 && AContainsB == 0) {
            return TileRangeIntersectionType.B_CONTAINS_2_A_0;
        } else if (BContainsA == 2 && AContainsB == 1) {
            return TileRangeIntersectionType.B_CONTAINS_2_A_1;
        }

        if (!this.intersects(tileRange)) {

            TileRangeIntersectionType fullTouchingType = this.isFullTouching(tileRange);
            if (fullTouchingType != TileRangeIntersectionType.UNKNOWN) {
                return fullTouchingType;
            }
            return TileRangeIntersectionType.NO_INTERSECTION;
        }

        return TileRangeIntersectionType.UNKNOWN;
    }

    public void union(TileRange tileRange) {
        if (tileRange.getTileDepth() != this.tileDepth) {
            log.warn(
                    "Can't union tile ranges with different depth: {} and {}",
                    this.tileDepth,
                    tileRange.getTileDepth());
            return;
        }

        if (tileRange.getMinTileX() < this.minTileX) {
            this.minTileX = tileRange.getMinTileX();
        }

        if (tileRange.getMaxTileX() > this.maxTileX) {
            this.maxTileX = tileRange.getMaxTileX();
        }

        if (tileRange.getMinTileY() < this.minTileY) {
            this.minTileY = tileRange.getMinTileY();
        }

        if (tileRange.getMaxTileY() > this.maxTileY) {
            this.maxTileY = tileRange.getMaxTileY();
        }
    }
}
