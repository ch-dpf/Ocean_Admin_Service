package org.ocean.admin.gis.util;

import org.geotools.api.referencing.operation.MathTransform;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.locationtech.jts.operation.union.CascadedPolygonUnion;
import org.locationtech.jts.operation.union.UnionStrategy;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;

import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/** 按行保存有效像元的边界，避免为每个像元创建多边形。像元坐标指向像元外沿。 */
public final class RasterFootprintBuilder {
    private static final double GEOGRAPHIC_BOUNDARY_TOLERANCE = 1e-6;
    private static final GeometryFactory PIXELS = new GeometryFactory();
    private static final GeometryFactory GEOGRAPHIC = new GeometryFactory(new PrecisionModel(), 4326);
    private final int width;
    private final int maximumSegments;
    private final List<LineString> segments = new ArrayList<>();
    private final Map<Long, Integer> verticalStarts = new HashMap<>();
    private BitSet previous = new BitSet();
    private int rowIndex;
    private boolean finished;

    public RasterFootprintBuilder(int width, int maximumSegments) {
        if (width < 1 || maximumSegments < 4) throw new IllegalArgumentException("轮廓尺寸或线段限额无效");
        this.width = width;
        this.maximumSegments = maximumSegments;
    }

    public void acceptRow(BitSet current) {
        if (finished || current.length() > width) throw new IllegalStateException("轮廓行状态或宽度无效");
        BitSet changed = (BitSet) previous.clone();
        changed.xor(current);
        for (int start = changed.nextSetBit(0); start >= 0;) {
            int orientationEnd = previous.get(start) ? previous.nextClearBit(start) : previous.nextSetBit(start);
            int end = Math.min(changed.nextClearBit(start), orientationEnd < 0 ? width : orientationEnd);
            addSegment(start, rowIndex, end, rowIndex);
            start = changed.nextSetBit(end);
        }
        Set<Long> active = new HashSet<>();
        for (int start = current.nextSetBit(0); start >= 0;) {
            int end = Math.min(width, current.nextClearBit(start));
            // 区分左右边界，避免将对角接触像元的线段错误合并。
            active.add(start * 2L);
            active.add(end * 2L + 1);
            start = current.nextSetBit(end);
        }
        for (var iterator = verticalStarts.entrySet().iterator(); iterator.hasNext();) {
            var segment = iterator.next();
            if (!active.contains(segment.getKey())) {
                double x = segment.getKey() / 2;
                addSegment(x, segment.getValue(), x, rowIndex);
                iterator.remove();
            }
        }
        for (Long key : active) verticalStarts.putIfAbsent(key, rowIndex);
        previous = (BitSet) current.clone();
        rowIndex++;
    }

    public Geometry buildGeometry() {
        if (finished) throw new IllegalStateException("轮廓已构建");
        acceptRow(new BitSet());
        finished = true;
        if (segments.isEmpty()) throw failure("EMPTY_GEOMETRY", "栅格不包含有效像元");
        Polygonizer polygonizer = new Polygonizer(true);
        polygonizer.add(segments);
        Geometry geometry = polygonizer.getGeometry();
        // 只提取有效面的模式已检查像元环；保留线网错误检查，投影后再校验最终多面。
        if (geometry.isEmpty() || !polygonizer.getDangles().isEmpty()
                || !polygonizer.getCutEdges().isEmpty() || !polygonizer.getInvalidRingLines().isEmpty()) {
            throw failure("INVALID_EXTENT", "有效像元边界无法构成有效轮廓");
        }
        return geometry;
    }

    private void addSegment(double x1, double y1, double x2, double y2) {
        if (segments.size() >= maximumSegments) {
            throw failure("FOOTPRINT_TOO_COMPLEX", "有效数据轮廓超出线段限额：" + maximumSegments);
        }
        segments.add(PIXELS.createLineString(new Coordinate[]{new Coordinate(x1, y1), new Coordinate(x2, y2)}));
    }

    /** 从四条图边沿四邻域探查背景；遇到数据即停止，封闭区域自然归入覆盖面。 */
    public static final class Coverage {
        private static final int MAX_GRID_SIDE = 1024;
        private final int width, height, maximumSegments;
        private long step = 1;
        private int columns, rows;
        private BitSet solid;
        private boolean allValid;
        private Coordinate validPixel;
        private double nearestDistance = Double.POSITIVE_INFINITY;

        public Coverage(int width, int height, int maximumSegments) {
            this.width = width;
            this.height = height;
            this.maximumSegments = maximumSegments;
            while (Math.ceilDiv(Math.max(width, height), step) > MAX_GRID_SIDE) step *= 2;
            columns = (int) Math.ceilDiv(width, step);
            rows = (int) Math.ceilDiv(height, step);
        }

        public void markAllValid() { allValid = true; }
        public long step() { return allValid ? 1 : step; }
        public Coordinate validPixel() { return validPixel; }

        public void traceExterior(CellProbe probe, Runnable heartbeat) throws IOException {
            solid = fillEnclosed(columns, rows, (x, y) -> {
                int left = (int) (x * step), top = (int) (y * step);
                Coordinate point = probe.findValidPixel(left, top,
                        (int) Math.min(step, width - left), (int) Math.min(step, height - top));
                if (point == null) return false;
                double distance = Math.hypot(point.x - width * 0.5, point.y - height * 0.5);
                if (distance < nearestDistance) {
                    nearestDistance = distance;
                    validPixel = point;
                }
                return true;
            }, heartbeat);
        }

        @FunctionalInterface
        public interface CellProbe {
            Coordinate findValidPixel(int left, int top, int width, int height) throws IOException;
        }

        @FunctionalInterface
        private interface Occupancy {
            boolean hasData(int x, int y) throws IOException;
        }

        private static BitSet fillEnclosed(int columns, int rows, Occupancy occupancy, Runnable heartbeat)
                throws IOException {
            // 补一圈背景，让四条图边和分离地块之间的空白从同一个起点可达。
            int stride = columns + 2, size = stride * (rows + 2);
            BitSet visited = new BitSet(size);
            BitSet filled = new BitSet(columns * rows);
            filled.set(0, columns * rows);
            int[] pending = new int[size];
            int count = 1, processed = 0;
            visited.set(0);
            int[] offsets = {-stride, stride, -1, 1};
            while (count > 0) {
                if ((processed++ & 4095) == 0) heartbeat.run();
                int cell = pending[--count];
                int x = cell % stride - 1, y = cell / stride - 1;
                if (x >= 0 && x < columns && y >= 0 && y < rows) {
                    if (occupancy.hasData(x, y)) continue;
                    filled.clear(y * columns + x);
                }
                for (int offset : offsets) {
                    if ((offset == -1 && x == -1) || (offset == 1 && x == columns)) continue;
                    int next = cell + offset;
                    if (next >= 0 && next < size && !visited.get(next)) {
                        visited.set(next);
                        pending[count++] = next;
                    }
                }
            }
            return filled;
        }

        public boolean coarsenAfterLimit(FootprintException ex, Runnable heartbeat) throws IOException {
            if (!"FOOTPRINT_TOO_COMPLEX".equals(ex.code()) || allValid || step >= Math.max(width, height)) return false;
            int previousColumns = columns;
            BitSet previous = solid;
            columns = Math.ceilDiv(columns, 2);
            rows = Math.ceilDiv(rows, 2);
            step *= 2;
            BitSet merged = new BitSet(columns * rows);
            for (int i = previous.nextSetBit(0); i >= 0; i = previous.nextSetBit(i + 1)) {
                merged.set((i / previousColumns / 2) * columns + i % previousColumns / 2);
            }
            // 合并网格可能封住原本连通的窄口，再从外围判定一次。
            solid = fillEnclosed(columns, rows, (x, y) -> merged.get(y * columns + x), heartbeat);
            return true;
        }

        public Geometry buildGeometry(Runnable heartbeat) {
            if (allValid) return PIXELS.toGeometry(new Envelope(0, width, 0, height));
            if (solid.isEmpty()) return PIXELS.createMultiPolygon();
            RasterFootprintBuilder builder = new RasterFootprintBuilder(columns, maximumSegments);
            for (int y = 0; y < rows; y++) {
                if ((y & 255) == 0) heartbeat.run();
                builder.acceptRow(solid.get(y * columns, (y + 1) * columns));
            }
            Geometry geometry = builder.buildGeometry();
            geometry.apply((CoordinateFilter) point -> {
                point.x = Math.min(point.x * step, width);
                point.y = Math.min(point.y * step, height);
            });
            geometry.geometryChanged();
            return geometry;
        }
    }

    /** 加密在像元空间完成，保留全球覆盖的方向及投影转换后弯曲的边界。 */
    public static Geometry toGeographic(Geometry pixels, MathTransform gridToSource,
            MathTransform toGeographic, double left, double top, int width, int height,
            int maximumCoordinates, Runnable heartbeat, Consumer<ProgressStage> progress) throws Exception {
        List<Polygon> polygons = new ArrayList<>();
        long totalSegments = 0;
        for (int i = 0; i < pixels.getNumGeometries(); i++) {
            Polygon polygon = (Polygon) pixels.getGeometryN(i);
            totalSegments += polygon.getExteriorRing().getNumPoints() - 1;
        }
        long total = totalSegments;
        long[] transformed = {0};
        LongConsumer segmentDone = count -> progress.accept(ProgressStage.determinate("FOOTPRINT_TRANSFORMING",
                "转换轮廓源边界段", transformed[0] += count, total, ProgressUnit.SEGMENT));
        progress.accept(ProgressStage.determinate("FOOTPRINT_TRANSFORMING", "转换轮廓源边界段", 0, total, ProgressUnit.SEGMENT));
        CoordinateBudget budget = new CoordinateBudget(maximumCoordinates, heartbeat);
        double maximumStep = Math.max(width, height) / 128d;
        for (int i = 0; i < pixels.getNumGeometries(); i++) {
            Polygon pixelPolygon = (Polygon) pixels.getGeometryN(i);
            LinearRing shell = transformRing(pixelPolygon.getExteriorRing(), gridToSource, toGeographic,
                    left, top, maximumStep, budget, segmentDone);
            Polygon unwrapped = GEOGRAPHIC.createPolygon(shell);
            Envelope bounds = unwrapped.getEnvelopeInternal();
            if (bounds.getWidth() > 360 + GEOGRAPHIC_BOUNDARY_TOLERANCE) {
                throw failure("INVALID_EXTENT", "栅格经度跨度超过360度");
            }
            int first = (int) Math.floor((bounds.getMinX() + 180) / 360);
            int last = (int) Math.floor((bounds.getMaxX() + 180) / 360);
            if (first != last && !unwrapped.isValid()) throw failure("INVALID_EXTENT", "坐标转换后的轮廓无效");
            for (int offset = first; offset <= last; offset++) {
                heartbeat.run();
                Envelope zone = new Envelope(-180 + offset * 360d, 180 + offset * 360d, -90, 90);
                if (bounds.getMinX() >= zone.getMaxX() || bounds.getMaxX() <= zone.getMinX()) continue;
                Geometry part = unwrapped;
                if (!zone.contains(bounds)) {
                    part = OverlayNGRobust.overlay(unwrapped, GEOGRAPHIC.toGeometry(zone), OverlayNG.INTERSECTION);
                }
                if (offset != 0) part = AffineTransformation.translationInstance(-offset * 360d, 0).transform(part);
                collectPolygons(part, polygons);
            }
        }
        heartbeat.run();
        progress.accept(ProgressStage.determinate("FOOTPRINT_VALIDATING", "校验地理轮廓", 0, 1, ProgressUnit.OPERATION));
        Geometry result = GEOGRAPHIC.createMultiPolygon(polygons.toArray(Polygon[]::new));
        if (result.isEmpty()) throw failure("INVALID_EXTENT", "归一化后的栅格轮廓为空");
        // 合法的多面已表示完整覆盖区。仅在归一化产生共边或重叠时才执行拓扑合并。
        if (!result.isValid()) {
            if (polygons.size() < 2) throw failure("INVALID_EXTENT", "归一化后的栅格轮廓无效");
            // 仅允许修复有效分片之间的共边与重叠，单个分片自身的投影错误仍需报错。
            for (Polygon part : polygons) {
                heartbeat.run();
                if (!part.isValid()) throw failure("INVALID_EXTENT", "坐标转换后的轮廓无效");
            }
            result = mergeParts(polygons, heartbeat, progress);
            // 全球栅格的首尾列可能在经度归一化后接合，把原来的边缘缺口围成内环。
            // 填平新内环后，归并原来位于孔中的独立地块，保持多面有效。
            List<Polygon> shells = new ArrayList<>();
            boolean hasHoles = false;
            for (int i = 0; i < result.getNumGeometries(); i++) {
                Polygon polygon = (Polygon) result.getGeometryN(i);
                hasHoles |= polygon.getNumInteriorRing() > 0;
                shells.add(GEOGRAPHIC.createPolygon(polygon.getExteriorRing()));
            }
            if (hasHoles) result = shells.size() == 1 ? shells.getFirst() : mergeParts(shells, heartbeat, progress);
            if (result instanceof Polygon polygon) result = GEOGRAPHIC.createMultiPolygon(new Polygon[]{polygon});
            heartbeat.run();
            progress.accept(ProgressStage.determinate("FOOTPRINT_VALIDATING", "校验合并后的地理轮廓", 0, 1, ProgressUnit.OPERATION));
            if (result.isEmpty() || !result.isValid()) throw failure("INVALID_EXTENT", "归一化后的栅格轮廓无效");
        }
        if (result.getNumPoints() > maximumCoordinates) throw failure("FOOTPRINT_TOO_COMPLEX", "地理轮廓超出坐标限额");
        heartbeat.run();
        progress.accept(ProgressStage.determinate("FOOTPRINT_VALIDATING", "地理轮廓校验完成", 1, 1, ProgressUnit.OPERATION));
        return result;
    }

    /** 复用空间索引安排合并顺序，每完成一次两两合并就上报进度并检查租约。 */
    private static Geometry mergeParts(List<Polygon> polygons, Runnable heartbeat, Consumer<ProgressStage> progress) {
        int total = polygons.size() - 1;
        LongConsumer report = count -> progress.accept(ProgressStage.determinate(
                "FOOTPRINT_MERGING", "合并地理轮廓分片", count, total, ProgressUnit.OPERATION));
        heartbeat.run();
        report.accept(0);
        return CascadedPolygonUnion.union(polygons, new UnionStrategy() {
            private int completed;

            @Override public Geometry union(Geometry first, Geometry second) {
                Geometry merged = OverlayNGRobust.overlay(first, second, OverlayNG.UNION);
                heartbeat.run();
                report.accept(++completed);
                return merged;
            }

            @Override public boolean isFloatingPrecision() { return true; }
        });
    }

    private static void collectPolygons(Geometry geometry, List<Polygon> polygons) {
        if (geometry instanceof Polygon polygon) {
            if (!polygon.isEmpty()) polygons.add(polygon);
        } else if (geometry instanceof GeometryCollection collection) {
            for (int i = 0; i < collection.getNumGeometries(); i++) collectPolygons(collection.getGeometryN(i), polygons);
        }
    }

    private static LinearRing transformRing(LineString ring, MathTransform gridToSource,
            MathTransform toGeographic, double left, double top, double maximumStep,
            CoordinateBudget budget, LongConsumer segmentDone) throws Exception {
        List<Coordinate> coordinates = new ArrayList<>();
        Coordinate[] original = ring.getCoordinates();
        Coordinate first = transform(original[0], gridToSource, toGeographic, left, top);
        budget.add(coordinates, first);
        for (int i = 1; i < original.length; i++) {
            Coordinate end = transform(original[i], gridToSource, toGeographic, left, top);
            densify(original[i - 1], original[i], coordinates.getLast(), end, gridToSource, toGeographic,
                    left, top, maximumStep, 0, coordinates, budget);
            segmentDone.accept(1);
        }
        for (int i = 1; i < coordinates.size(); i++) {
            double previousX = coordinates.get(i - 1).x;
            coordinates.get(i).x = nearestLongitude(coordinates.get(i).x, previousX);
        }
        if (Math.abs(coordinates.getLast().x - coordinates.getFirst().x) > GEOGRAPHIC_BOUNDARY_TOLERANCE) {
            throw failure("UNSUPPORTED_POLAR_FOOTPRINT", "轮廓环绕极点，无法构成普通经纬度多边形");
        }
        coordinates.set(coordinates.size() - 1, new Coordinate(coordinates.getFirst()));
        return GEOGRAPHIC.createLinearRing(coordinates.toArray(Coordinate[]::new));
    }

    private static void densify(Coordinate startPixel, Coordinate endPixel, Coordinate start, Coordinate end,
            MathTransform gridToSource, MathTransform toGeographic, double left, double top, double maximumStep,
            int depth, List<Coordinate> coordinates, CoordinateBudget budget) throws Exception {
        Coordinate middlePixel = new Coordinate((startPixel.x + endPixel.x) / 2, (startPixel.y + endPixel.y) / 2);
        Coordinate middle = transform(middlePixel, gridToSource, toGeographic, left, top);
        double endX = nearestLongitude(end.x, start.x);
        double middleX = nearestLongitude(middle.x, (start.x + endX) / 2);
        boolean split = startPixel.distance(endPixel) > maximumStep
                || Math.abs(middleX - (start.x + endX) / 2) > GEOGRAPHIC_BOUNDARY_TOLERANCE
                || Math.abs(middle.y - (start.y + end.y) / 2) > GEOGRAPHIC_BOUNDARY_TOLERANCE;
        if (split && depth < 24) {
            densify(startPixel, middlePixel, start, middle, gridToSource, toGeographic,
                    left, top, maximumStep, depth + 1, coordinates, budget);
            densify(middlePixel, endPixel, middle, end, gridToSource, toGeographic,
                    left, top, maximumStep, depth + 1, coordinates, budget);
        } else {
            if (split) throw failure("INVALID_EXTENT", "轮廓转换未收敛");
            budget.add(coordinates, end);
        }
    }

    private static Coordinate transform(Coordinate pixel, MathTransform gridToSource,
            MathTransform toGeographic, double left, double top) throws Exception {
        double[] point = {left + pixel.x, top + pixel.y};
        gridToSource.transform(point, 0, point, 0, 1);
        toGeographic.transform(point, 0, point, 0, 1);
        double longitude = point[0], latitude = point[1];
        if (!Double.isFinite(longitude) || !Double.isFinite(latitude)
                || latitude < -90 - GEOGRAPHIC_BOUNDARY_TOLERANCE || latitude > 90 + GEOGRAPHIC_BOUNDARY_TOLERANCE) {
            throw failure("INVALID_EXTENT", "GeoTIFF 转换后的经纬度范围无效");
        }
        if (Math.abs(longitude - 180) <= GEOGRAPHIC_BOUNDARY_TOLERANCE) longitude = 180;
        else if (Math.abs(longitude + 180) <= GEOGRAPHIC_BOUNDARY_TOLERANCE) longitude = -180;
        return new Coordinate(longitude, Math.clamp(latitude, -90d, 90d));
    }

    private static double nearestLongitude(double longitude, double anchor) {
        return longitude + Math.rint((anchor - longitude) / 360) * 360;
    }

    private static final class CoordinateBudget {
        private final int maximum;
        private final Runnable heartbeat;
        private int count;
        private CoordinateBudget(int maximum, Runnable heartbeat) { this.maximum = maximum; this.heartbeat = heartbeat; }
        private void add(List<Coordinate> coordinates, Coordinate coordinate) {
            if (++count > maximum) throw failure("FOOTPRINT_TOO_COMPLEX", "轮廓转换超出坐标限额：" + maximum);
            if ((count & 4095) == 0) heartbeat.run();
            coordinates.add(coordinate);
        }
    }

    private static FootprintException failure(String code, String message) { return new FootprintException(code, message); }

    public static final class FootprintException extends IllegalArgumentException {
        private final String code;
        private FootprintException(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }
}
