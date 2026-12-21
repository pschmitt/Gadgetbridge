/*  Copyright (C) 2025 Dany Mestas

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Date;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.model.ActivityPoint;
import nodomain.freeyourgadget.gadgetbridge.model.ActivityTrack;
import nodomain.freeyourgadget.gadgetbridge.model.GPSCoordinate;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.XiaomiActivityFileId;
import nodomain.freeyourgadget.gadgetbridge.service.devices.xiaomi.activity.impl.WorkoutDetailsParser.WorkoutDetailRecord;
import nodomain.freeyourgadget.gadgetbridge.util.CheckSums;

public class WorkoutDetailsParserTest {
    // SPORTS=1, OUTDOOR_RUNNING subtype=0x01, DETAILS detailType=0x00
    private static final int TYPE_SPORTS = 1;
    private static final int SUBTYPE_OUTDOOR_RUNNING = 0x01;
    private static final int DETAIL_TYPE_DETAILS = 0x00;

    // ---- helpers ----

    private static XiaomiActivityFileId makeFileId(final int version) {
        return new XiaomiActivityFileId(
                new Date(1700000000000L), // arbitrary timestamp
                0,                        // timezone
                TYPE_SPORTS,
                SUBTYPE_OUTDOOR_RUNNING,
                DETAIL_TYPE_DETAILS,
                version
        );
    }

    /**
     * Build a DETAILS binary payload for the given version with one or more segments.
     *
     * @param version  2, 3, 4, 5, or 6
     * @param segments each element is a Segment: {startTs, records[][]}
     *                 records[][] is an int[] per record with field values
     *                 v2: [hr, calories]
     *                 v3: [calories, hr, speed_int32]
     *                 v4: [hr, events, stroke_rate]
     *                 v5: [steps, hr, events, calories, spo2, cadence, pace_int16]
     *                 v6: [steps, hr, distance_dm, stride, cadence, pace_int16]
     */
    private static byte[] buildBytes(final int version, final Segment... segments) {
        final byte[] signature;
        final int segmentHeaderSize;
        final int recordSize;
        final int tsPosition;

        switch (version) {
            case 2:
                signature = new byte[]{(byte) 0xC0};
                segmentHeaderSize = 9;
                recordSize = 2;
                tsPosition = 4;
                break;
            case 3:
                signature = new byte[]{(byte) 0xCC, (byte) 0xCC, (byte) 0xC0};
                segmentHeaderSize = 17;
                recordSize = 6;
                tsPosition = 8;
                break;
            case 4:
                signature = new byte[]{(byte) 0xFF, (byte) 0xFF};
                segmentHeaderSize = 13;
                recordSize = 3;
                tsPosition = 4;
                break;
            case 5:
                signature = new byte[]{(byte) 0xEC, (byte) 0xCC, (byte) 0xC0, (byte) 0x0C, (byte) 0xC0};
                segmentHeaderSize = 17;
                recordSize = 8;
                tsPosition = 8;
                break;
            case 6:
                signature = new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0x8B, (byte) 0xFF};
                segmentHeaderSize = 13;
                recordSize = 12;
                tsPosition = 4;
                break;
            case 9:
                signature = new byte[]{
                        (byte) 0xFF, (byte) 0xFF, (byte) 0xF8, (byte) 0xBF,
                        (byte) 0xFB, (byte) 0xBB, (byte) 0xBF
                };
                segmentHeaderSize = 27;
                recordSize = 25;
                tsPosition = 8;
                break;
            default:
                throw new IllegalArgumentException("Unknown version: " + version);
        }

        final int nrPosition = tsPosition - 4;

        // Compute total size: 7 (fileId) + 1 (padding) + sig + segments + 4 (CRC)
        int dataSize = 7 + 1 + signature.length;
        for (final Segment seg : segments) {
            dataSize += segmentHeaderSize + seg.records.length * recordSize;
        }
        dataSize += 4; // CRC32

        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);

        // fileId placeholder (7 bytes) + padding
        buf.put(new byte[7]);
        buf.put((byte) 0);

        // signature
        buf.put(signature);

        // segments
        for (final Segment seg : segments) {
            // Build segment header
            final byte[] hdr = new byte[segmentHeaderSize];
            final ByteBuffer hdrBuf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            hdrBuf.putInt(nrPosition, seg.records.length);
            hdrBuf.putInt(tsPosition, seg.startTs);
            if (version == 4) {
                // Rowing v4 segment header: offset 8 = phase, offset 9-12 = strokes.
                hdrBuf.put(8, (byte) seg.phase);
                hdrBuf.putInt(9, seg.strokes);
            }
            buf.put(hdr);

            // records
            for (final int[] rec : seg.records) {
                switch (version) {
                    case 2:
                        buf.put((byte) rec[0]); // hr
                        buf.put((byte) rec[1]); // calories
                        break;
                    case 3:
                        buf.put((byte) rec[0]); // calories
                        buf.put((byte) rec[1]); // hr
                        buf.putInt(rec[2]);      // speed
                        break;
                    case 4:
                        buf.put((byte) rec[0]); // hr
                        buf.put((byte) rec[1]); // events
                        buf.put((byte) rec[2]); // stroke rate
                        break;
                    case 5:
                        buf.put((byte) rec[0]); // steps
                        buf.put((byte) rec[1]); // hr
                        buf.put((byte) rec[2]); // events
                        buf.put((byte) rec[3]); // calories
                        buf.put((byte) rec[4]); // spo2
                        buf.put((byte) rec[5]); // cadence
                        buf.putShort((short) rec[6]); // pace
                        break;
                    case 9:
                        buf.put((byte) rec[0]); // steps, in the low nibble
                        buf.put((byte) rec[1]); // hr
                        buf.put(new byte[23]);  // 23 unidentified bytes
                        break;
                    case 6:
                        buf.put((byte) rec[0]); // steps, in the low nibble
                        buf.put((byte) rec[1]); // hr
                        buf.put((byte) rec[2]); // distance (dm)
                        buf.put((byte) rec[3]); // stride (cm)
                        buf.putInt(0);          // reserved
                        buf.put((byte) 0);      // reserved
                        buf.put((byte) rec[4]); // cadence
                        buf.putShort((short) rec[5]); // pace
                        break;
                }
            }
        }

        // CRC32 over everything except the last 4 bytes
        final byte[] arr = buf.array();
        final int crc = CheckSums.getCRC32(arr, 0, arr.length - 4);
        buf.putInt(crc);

        return buf.array();
    }

    private static class Segment {
        final int startTs;
        final int[][] records;
        final int phase;   // rowing v4 only: 0x81 active / 0x82 rest
        final int strokes; // rowing v4 only: per-segment strokes

        Segment(final int startTs, final int[][] records) {
            this(startTs, records, 0, 0);
        }

        Segment(final int startTs, final int[][] records, final int phase, final int strokes) {
            this.startTs = startTs;
            this.records = records;
            this.phase = phase;
            this.strokes = strokes;
        }
    }

    // ---- tests ----

    @Test
    public void testV2SingleSegment() {
        final int startTs = 1700000100;
        final byte[] bytes = buildBytes(2,
                new Segment(startTs, new int[][]{
                        {72, 5},   // hr=72, calories=5
                        {85, 6},   // hr=85, calories=6
                        {90, 7},   // hr=90, calories=7
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(2), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());

        assertEquals(startTs,     records.get(0).ts);
        assertEquals(72,          records.get(0).hr);

        assertEquals(startTs + 1, records.get(1).ts);
        assertEquals(85,          records.get(1).hr);

        assertEquals(startTs + 2, records.get(2).ts);
        assertEquals(90,          records.get(2).hr);
    }

    @Test
    public void testV3SingleSegment() {
        final int startTs = 1700001000;
        final byte[] bytes = buildBytes(3,
                new Segment(startTs, new int[][]{
                        {10, 120, 500},  // calories=10, hr=120, speed=500
                        {12, 135, 520},
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(3), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());

        assertEquals(startTs, records.get(0).ts);
        assertEquals(120,     records.get(0).hr);

        assertEquals(startTs + 1, records.get(1).ts);
        assertEquals(135,         records.get(1).hr);
    }

    @Test
    public void testV5SingleSegment() {
        final int startTs = 1700002000;
        final byte[] bytes = buildBytes(5,
                new Segment(startTs, new int[][]{
                        {3, 155, 0, 8, 98, 170, 360},  // steps=3, hr=155, spo2=98, cadence=170, pace=360
                        {4, 160, 0, 9, 97, 172, 355},
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(5), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());

        assertEquals(startTs, records.get(0).ts);
        assertEquals(155,     records.get(0).hr);
        assertEquals(Integer.valueOf(3),  records.get(0).steps);
        assertEquals(Integer.valueOf(98), records.get(0).spo2);

        assertEquals(startTs + 1, records.get(1).ts);
        assertEquals(160,         records.get(1).hr);
        assertEquals(Integer.valueOf(97), records.get(1).spo2);

        assertEquals(Integer.valueOf(170), records.get(0).cadence);
        assertEquals(Integer.valueOf(172), records.get(1).cadence);
    }

    @Test
    public void testV2MultiSegment() {
        final int ts1 = 1700003000;
        final int ts2 = 1700003600; // second segment after a pause

        final byte[] bytes = buildBytes(2,
                new Segment(ts1, new int[][]{
                        {70, 4},
                        {75, 5},
                }),
                new Segment(ts2, new int[][]{
                        {80, 6},
                        {82, 7},
                        {84, 8},
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(2), bytes);

        assertNotNull(records);
        assertEquals(5, records.size());

        assertEquals(ts1,     records.get(0).ts);
        assertEquals(70,      records.get(0).hr);
        assertEquals(ts1 + 1, records.get(1).ts);
        assertEquals(75,      records.get(1).hr);

        assertEquals(ts2,     records.get(2).ts);
        assertEquals(80,      records.get(2).hr);
        assertEquals(ts2 + 1, records.get(3).ts);
        assertEquals(ts2 + 2, records.get(4).ts);
        assertEquals(84,      records.get(4).hr);
    }

    @Test
    public void testWrongSignatureReturnsNull() {
        // Build valid v2 bytes, then corrupt the signature byte
        final byte[] bytes = buildBytes(2,
                new Segment(1700000000, new int[][]{{60, 3}}));
        bytes[8] = (byte) 0xAB; // corrupt signature

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(2), bytes);

        assertNull(records);
    }

    @Test
    public void testUnknownVersionReturnsNull() {
        // Version 99 is not supported
        final XiaomiActivityFileId fileId = new XiaomiActivityFileId(
                new Date(1700000000000L), 0, TYPE_SPORTS, SUBTYPE_OUTDOOR_RUNNING, DETAIL_TYPE_DETAILS, 99);

        // Provide minimal byte array (content irrelevant since version check fails first)
        final byte[] bytes = new byte[20];

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(fileId, bytes);

        assertNull(records);
    }

    @Test
    public void testV3PreservesSpeedRaw() {
        final int startTs = 1700006000;
        final byte[] bytes = buildBytes(3,
                new Segment(startTs, new int[][]{
                        {10, 120, 500},   // speedRaw=500
                        {12, 135, 1024},  // speedRaw=1024
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(3), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());
        assertEquals(Integer.valueOf(500),  records.get(0).speedRaw);
        assertEquals(Integer.valueOf(1024), records.get(1).speedRaw);
    }

    @Test
    public void testGetActivityTrackV5() {
        final int startTs = 1700007000;
        final byte[] bytes = buildBytes(5,
                new Segment(startTs, new int[][]{
                        {3, 155, 0, 8, 98, 170, 360},
                        {4, 160, 0, 9, 97, 172, 355},
                }));

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(5), bytes);

        assertNotNull(track);
        final List<ActivityPoint> points = track.getAllPoints();
        assertEquals(2, points.size());

        assertEquals(startTs * 1000L, points.get(0).getTime().getTime());
        assertEquals(155, points.get(0).getHeartRate());
        assertEquals(170, points.get(0).getCadence());
        assertNull(points.get(0).getLocation()); // no GPS for non-GPS activities

        assertEquals((startTs + 1) * 1000L, points.get(1).getTime().getTime());
        assertEquals(160, points.get(1).getHeartRate());
        assertEquals(172, points.get(1).getCadence());

        // Non-rowing layouts have no confirmed interval phases → one segment, no markers.
        assertEquals(1, track.getSegments().size());
        assertNull(records(makeFileId(5), bytes).get(0).segmentIntensity);
    }

    /** Rowing v4 multi-segment → one ActivityTrack segment per interval, with the
     *  active/rest intensity and per-segment strokes carried through to SegmentInfo
     *  so the FIT exporter can emit a lap per interval. */
    @Test
    public void testGetActivityTrackV4MultiSegmentLaps() {
        final int ts1 = 1700005000;
        final int ts2 = ts1 + 350;
        final int ts3 = ts2 + 400;

        final byte[] bytes = buildBytes(4,
                new Segment(ts1, new int[][]{
                        {140, 0, 32},
                        {142, 0, 33},
                }, 0x81, 48),   // active, 48 strokes
                new Segment(ts2, new int[][]{
                        {110, 0, 0},
                        {108, 0, 0},
                }, 0x82, 0),    // rest, no strokes
                new Segment(ts3, new int[][]{
                        {150, 0, 36},
                        {152, 0, 37},
                        {154, 0, 38},
                }, 0x81, 79));  // active, 79 strokes

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(4), bytes);
        assertNotNull(track);

        // One segment per interval; points partitioned by interval.
        assertEquals(3, track.getSegments().size());
        assertEquals(2, track.getSegments().get(0).size());
        assertEquals(2, track.getSegments().get(1).size());
        assertEquals(3, track.getSegments().get(2).size());

        final List<ActivityTrack.SegmentInfo> infos = track.getSegmentInfos();
        assertEquals(3, infos.size());
        assertEquals(ActivityTrack.SegmentIntensity.ACTIVE, infos.get(0).getIntensity());
        assertEquals(ActivityTrack.SegmentIntensity.REST, infos.get(1).getIntensity());
        assertEquals(ActivityTrack.SegmentIntensity.ACTIVE, infos.get(2).getIntensity());
        assertEquals(Integer.valueOf(48), infos.get(0).getStrokes());
        assertNull(infos.get(1).getStrokes()); // 0 strokes → not encoded
        assertEquals(Integer.valueOf(79), infos.get(2).getStrokes());
    }

    private static List<WorkoutDetailRecord> records(final XiaomiActivityFileId id, final byte[] bytes) {
        return WorkoutDetailsParser.parseBytes(id, bytes);
    }

    @Test
    public void testV4SingleSegment() {
        // Rowing: hr 92-164 typical, stroke rate 30-40 spm typical
        final int startTs = 1700004000;
        final byte[] bytes = buildBytes(4,
                new Segment(startTs, new int[][]{
                        // hr, events, stroke_rate
                        {142, 0, 33},
                        {145, 1, 34},
                        {148, 0, 35},
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(4), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());

        assertEquals(startTs,     records.get(0).ts);
        assertEquals(142,         records.get(0).hr);
        assertEquals(Integer.valueOf(33), records.get(0).cadence);

        assertEquals(startTs + 1, records.get(1).ts);
        assertEquals(145,         records.get(1).hr);
        assertEquals(Integer.valueOf(34), records.get(1).cadence);

        assertEquals(startTs + 2, records.get(2).ts);
        assertEquals(148,         records.get(2).hr);
        assertEquals(Integer.valueOf(35), records.get(2).cadence);
    }

    @Test
    public void testV4MultiSegment() {
        // Rowing workouts are split into multiple segments (rest periods between rowing intervals)
        final int ts1 = 1700005000;
        final int ts2 = ts1 + 350;

        final byte[] bytes = buildBytes(4,
                new Segment(ts1, new int[][]{
                        {140, 0, 32},
                        {142, 0, 33},
                }),
                new Segment(ts2, new int[][]{
                        {150, 1, 36},
                        {152, 0, 37},
                        {154, 0, 38},
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(4), bytes);

        assertNotNull(records);
        assertEquals(5, records.size());

        assertEquals(ts1,     records.get(0).ts);
        assertEquals(140,     records.get(0).hr);
        assertEquals(Integer.valueOf(32), records.get(0).cadence);

        assertEquals(ts2,     records.get(2).ts);
        assertEquals(150,     records.get(2).hr);
        assertEquals(Integer.valueOf(36), records.get(2).cadence);

        assertEquals(ts2 + 2, records.get(4).ts);
        assertEquals(154,     records.get(4).hr);
        assertEquals(Integer.valueOf(38), records.get(4).cadence);
    }

    @Test
    public void testV6SingleSegment() {
        final int startTs = 1700009000;
        final byte[] bytes = buildBytes(6,
                new Segment(startTs, new int[][]{
                        // steps (calories in the high nibble), hr, distance, stride, cadence, pace
                        {0x53, 165, 22, 82, 164, 430},
                        {0x42, 167, 24, 84, 168, 425},
                }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(6), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());

        assertEquals(startTs, records.get(0).ts);
        assertEquals(165,     records.get(0).hr);
        assertEquals(Integer.valueOf(3), records.get(0).steps);
        assertEquals(Integer.valueOf(164), records.get(0).cadence);
        assertEquals(Integer.valueOf(22), records.get(0).distanceDm);
        assertEquals(Integer.valueOf(430), records.get(0).paceSecPerKm);
        // shaped by pace 430 / 425 s/km, scaled to the (22 + 24) dm the segment covers
        assertEquals(2.2865f, records.get(0).speedMps, 0.0001f);

        assertEquals(startTs + 1, records.get(1).ts);
        assertEquals(167,         records.get(1).hr);
        assertEquals(Integer.valueOf(2), records.get(1).steps);
        assertEquals(Integer.valueOf(168), records.get(1).cadence);
        assertEquals(2.3135f, records.get(1).speedMps, 0.0001f);
        assertEquals(4.6f, records.get(0).speedMps + records.get(1).speedMps, 0.0001f);
    }

    @Test
    public void testGetActivityTrackV6() {
        final int startTs = 1700010000;
        final byte[] bytes = buildBytes(6,
                new Segment(startTs, new int[][]{
                        {3, 170, 20, 85, 170, 400},
                        {3, 172, 22, 86, 172, 390},
                }));

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(6), bytes);

        assertNotNull(track);
        final List<ActivityPoint> points = track.getAllPoints();
        assertEquals(2, points.size());

        assertEquals(startTs * 1000L, points.get(0).getTime().getTime());
        assertEquals(170, points.get(0).getHeartRate());
        assertEquals(170, points.get(0).getCadence());
        assertNull(points.get(0).getLocation());
        assertEquals(2.0734f, points.get(0).getSpeed(), 0.001f);

        assertEquals((startTs + 1) * 1000L, points.get(1).getTime().getTime());
        assertEquals(172, points.get(1).getHeartRate());
        assertEquals(172, points.get(1).getCadence());
        assertEquals(2.1266f, points.get(1).getSpeed(), 0.001f);
    }

    /// A stopped belt covers no distance, which plots as zero speed.
    @Test
    public void testGetActivityTrackV6_standstillIsZeroSpeed() {
        final int startTs = 1700011000;
        final byte[] bytes = buildBytes(6,
                new Segment(startTs, new int[][]{
                        {0, 80, 0, 0, 0, 0},
                }));

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(6), bytes);

        assertNotNull(track);
        final ActivityPoint p = track.getAllPoints().get(0);
        assertEquals(0f, p.getSpeed(), 0.0001f);
        assertEquals(-1, p.getCadence());
    }

    @Test
    public void testGetActivityTrackV2() {
        final int startTs = 1700008000;
        final byte[] bytes = buildBytes(2,
                new Segment(startTs, new int[][]{
                        {72, 5},
                        {85, 6},
                }));

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(2), bytes);

        assertNotNull(track);
        final List<ActivityPoint> points = track.getAllPoints();
        assertEquals(2, points.size());
        assertEquals(startTs * 1000L, points.get(0).getTime().getTime());
        assertEquals(72, points.get(0).getHeartRate());
        assertNull(points.get(0).getLocation());
        assertEquals(85, points.get(1).getHeartRate());
    }

    @Test
    public void testMergeOntoTrackPatchesHrAndCadence() {
        // Two ActivityPoints (e.g. from GPS) at ts and ts+1; merge a v4 DETAILS file
        // with overlapping timestamps and verify the points pick up HR + cadence.
        final int startTs = 1700020000;
        final byte[] bytes = buildBytes(4,
                new Segment(startTs, new int[][]{
                        {142, 0, 33},
                        {145, 0, 34},
                }));

        final ActivityPoint p0 = new ActivityPoint(new Date(startTs * 1000L));
        final ActivityPoint p1 = new ActivityPoint(new Date((startTs + 1) * 1000L));
        final ActivityTrack track = new ActivityTrack();
        track.addTrackPoint(p0);
        track.addTrackPoint(p1);

        WorkoutDetailsParser.mergeOntoTrack(track, makeFileId(4), bytes);

        assertEquals(2, track.getAllPoints().size());
        assertEquals(142, p0.getHeartRate());
        assertEquals(33,  p0.getCadence());
        assertEquals(145, p1.getHeartRate());
        assertEquals(34,  p1.getCadence());
    }

    @Test
    public void testMergeOntoTrackAppendsRecordsMissingFromGps() {
        // GPS file lost fix mid-trip: track has points at ts and ts+2, DETAILS has
        // continuous records at ts, ts+1, ts+2. Merge should patch matching points and
        // append a location-less point at ts+1 so the HR chart stays continuous.
        final int startTs = 1700030000;
        final byte[] bytes = buildBytes(4,
                new Segment(startTs, new int[][]{
                        {110, 0, 60},
                        {120, 0, 62}, // ts+1 — no GPS point at this ts
                        {130, 0, 64},
                }));

        final ActivityPoint pGps0 = new ActivityPoint(new Date(startTs * 1000L));
        final ActivityPoint pGps2 = new ActivityPoint(new Date((startTs + 2) * 1000L));
        final ActivityTrack track = new ActivityTrack();
        track.addTrackPoint(pGps0);
        track.addTrackPoint(pGps2);

        WorkoutDetailsParser.mergeOntoTrack(track, makeFileId(4), bytes);

        final List<ActivityPoint> merged = track.getAllPoints();
        assertEquals(3, merged.size());
        assertEquals(startTs * 1000L,       merged.get(0).getTime().getTime());
        assertEquals((startTs + 1) * 1000L, merged.get(1).getTime().getTime());
        assertEquals((startTs + 2) * 1000L, merged.get(2).getTime().getTime());
        assertEquals(110, merged.get(0).getHeartRate());
        assertEquals(120, merged.get(1).getHeartRate());
        assertEquals(130, merged.get(2).getHeartRate());
        // Appended point has HR but no location (GPS fix loss).
        assertNull(merged.get(1).getLocation());
    }

    // ---- treadmill v5 (signature EC CC 80 28 06) ----

    /**
     * Build a treadmill-v5 DETAILS payload. Distinct signature on the same version 5 as the
     * cycling layout, so it needs its own builder. Single segment, no record-count field in
     * the 115-byte header (parser falls back to consuming the whole buffer); start ts lives at
     * header offset 2.
     *
     * @param records 8-byte records as hex
     */
    private static byte[] buildTreadmillV5Bytes(final int startTs, final String... records) {
        final byte[] signature = {(byte) 0xEC, (byte) 0xCC, (byte) 0x80, (byte) 0x28, (byte) 0x06};
        final int segmentHeaderSize = 115;
        final int recordSize = 8;

        final int dataSize = 7 + 1 + signature.length + segmentHeaderSize
                + records.length * recordSize + 4;
        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);

        buf.put(new byte[7]);      // fileId placeholder
        buf.put((byte) 0);         // padding
        buf.put(signature);

        final byte[] hdr = new byte[segmentHeaderSize];
        ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN).putInt(2, startTs);
        buf.put(hdr);

        for (final String rec : records) {
            buf.put(hex(rec));
        }

        final byte[] arr = buf.array();
        buf.putInt(CheckSums.getCRC32(arr, 0, arr.length - 4));
        return buf.array();
    }

    /// Mi Band 8 treadmill run, 21 Jun 2026 (#6335): six consecutive records.
    private static final String[] TREADMILL_V5_RECORDS = {
            "03 73 1B 59 00 00 00 00",
            "03 74 1B 59 00 00 00 00",
            "02 75 0F 4E 00 00 00 00",
            "03 76 1D 5E 00 00 00 00",
            "02 76 0F 4E 00 00 00 00",
            "03 76 1B 59 00 00 00 00",
    };

    @Test
    public void testV5TreadmillSingleSegment() {
        final int startTs = 1782063192;
        final byte[] bytes = buildTreadmillV5Bytes(startTs, TREADMILL_V5_RECORDS);

        final List<WorkoutDetailRecord> records =
                WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_TREADMILL, 5), bytes);

        assertNotNull(records);
        assertEquals(6, records.size());
        assertEquals(115, records.get(0).hr);
        assertEquals(3, records.get(0).steps.intValue());
        assertEquals(0, records.get(0).calories.intValue());
        assertEquals(27, records.get(0).distanceDm.intValue());
        assertEquals(89, records.get(0).stepLengthCm.intValue());
        assertEquals(2, records.get(2).steps.intValue());
        assertEquals(15, records.get(2).distanceDm.intValue());
        // timestamps increment per second from the segment start
        assertEquals(startTs, records.get(0).ts);
        assertEquals(startTs + 5, records.get(5).ts);
        // no cadence in the records: steps over the seconds so far, x 60
        assertEquals(180, records.get(0).cadence.intValue());
        assertEquals(16 * 60 / 6, records.get(5).cadence.intValue());
    }

    @Test
    public void testGetActivityTrackV5Treadmill() {
        final byte[] bytes = buildTreadmillV5Bytes(1782063192, TREADMILL_V5_RECORDS);

        final ActivityTrack track =
                new WorkoutDetailsParser().getActivityTrack(makeFileId(SUBTYPE_TREADMILL, 5), bytes);

        assertNotNull(track);
        final List<ActivityPoint> points = track.getAllPoints();
        assertEquals(6, points.size());
        assertEquals(115, points.get(0).getHeartRate());
        // speed from the per-second distance, averaged over the records around each one:
        // 27 + 27 + 15 dm over the first three seconds
        assertEquals(6.9f / 3, points.get(0).getSpeed(), 0.001f);
        // the records cover 14.0 m
        float metres = 0;
        for (final ActivityPoint point : points) {
            metres += point.getSpeed();
        }
        assertEquals(14.0f, metres, 0.3f);
    }

    // ---- HR-only layouts: outdoor cycling v3 (DF CF FB), elliptical v3 (FF FF),
    //      indoor cycling v6 (DF BB BB BF). Each has a distinct signature on an already-used
    //      version and a record whose only decoded field is HR at byte 1. ----

    /**
     * Build a single-segment HR-only DETAILS payload. Segment header is {@code nr | ts}
     * (4-byte ints at nrPos / tsPos) with the remainder zero-filled; each record is
     * {@code recordSize} bytes carrying HR at byte index 1 and zeros elsewhere.
     */
    private static byte[] buildHrOnlyBytes(final byte[] signature,
                                           final int segmentHeaderSize,
                                           final int recordSize,
                                           final int nrPos,
                                           final int tsPos,
                                           final int startTs,
                                           final int[] hrs) {
        final int dataSize = 7 + 1 + signature.length + segmentHeaderSize
                + hrs.length * recordSize + 4;
        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[7]);  // fileId placeholder
        buf.put((byte) 0);     // padding
        buf.put(signature);

        final byte[] hdr = new byte[segmentHeaderSize];
        final ByteBuffer hdrBuf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        hdrBuf.putInt(nrPos, hrs.length);
        hdrBuf.putInt(tsPos, startTs);
        buf.put(hdr);

        for (final int hr : hrs) {
            final byte[] rec = new byte[recordSize];
            rec[1] = (byte) hr; // HR at byte 1
            buf.put(rec);
        }

        final byte[] arr = buf.array();
        buf.putInt(CheckSums.getCRC32(arr, 0, arr.length - 4));
        return buf.array();
    }

    @Test
    public void testV3OutdoorCyclingHr() {
        final int startTs = 1751136604;
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xDF, (byte) 0xCF, (byte) 0xFB}, 17, 7, 4, 8,
                startTs, new int[]{130, 127, 124});

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(3), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(startTs, records.get(0).ts);
        assertEquals(130, records.get(0).hr);
        assertEquals(127, records.get(1).hr);
        assertEquals(124, records.get(2).hr);
    }

    @Test
    public void testV3EllipticalHr() {
        final int startTs = 1739182000;
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xFF, (byte) 0xFF}, 9, 3, 0, 4,
                startTs, new int[]{118, 140, 156});

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(3), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(startTs, records.get(0).ts);
        assertEquals(118, records.get(0).hr);
        assertEquals(140, records.get(1).hr);
        assertEquals(156, records.get(2).hr);
    }

    /// Elliptical record: steps in the low nibble of byte 0 (calories in the high nibble), HR,
    /// cadence.
    @Test
    public void testV3EllipticalStepsAndCadence() {
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xFF, (byte) 0xFF}, 9, 3, 0, 4,
                1739182000, new int[]{118, 140});
        final int records0 = 7 + 1 + 2 + 9;
        bytes[records0] = 0x52;
        bytes[records0 + 2] = (byte) 150;
        bytes[records0 + 3] = 0x01;
        bytes[records0 + 5] = (byte) 152;
        final ByteBuffer crc = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        crc.putInt(bytes.length - 4, CheckSums.getCRC32(bytes, 0, bytes.length - 4));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(0x0B, 3), bytes);

        assertNotNull(records);
        assertEquals(Integer.valueOf(2), records.get(0).steps);
        assertEquals(Integer.valueOf(150), records.get(0).cadence);
        assertEquals(140, records.get(1).hr);
        assertEquals(Integer.valueOf(1), records.get(1).steps);
        assertEquals(Integer.valueOf(152), records.get(1).cadence);
    }

    @Test
    public void testV6IndoorCyclingHr() {
        final int startTs = 1756745770;
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xDF, (byte) 0xBB, (byte) 0xBB, (byte) 0xBF}, 13, 9, 0, 4,
                startTs, new int[]{120, 133, 150});

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(6), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(startTs, records.get(0).ts);
        assertEquals(120, records.get(0).hr);
        assertEquals(133, records.get(1).hr);
        assertEquals(150, records.get(2).hr);
    }

    @Test
    public void testGetActivityTrackV3OutdoorCycling() {
        final int startTs = 1751136604;
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xDF, (byte) 0xCF, (byte) 0xFB}, 17, 7, 4, 8,
                startTs, new int[]{130, 0, 124});

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(3), bytes);

        assertNotNull(track);
        final List<ActivityPoint> points = track.getAllPoints();
        assertEquals(3, points.size());
        assertEquals(130, points.get(0).getHeartRate());
        // hr=0 → left unset on the point (default 0), no location either way
        assertNull(points.get(0).getLocation());
        assertEquals(124, points.get(2).getHeartRate());
    }

    @Test
    public void testV5OutdoorCyclingHr() {
        final int startTs = 1790152566;
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xDF, (byte) 0xCF, (byte) 0xFB}, 23, 7, 4, 8,
                startTs, new int[]{80, 133, 168});

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(5), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(startTs, records.get(0).ts);
        assertEquals(startTs + 2, records.get(2).ts);
        assertEquals(80, records.get(0).hr);
        assertEquals(133, records.get(1).hr);
        assertEquals(168, records.get(2).hr);
    }

    @Test
    public void testV5OutdoorCyclingSpeed() {
        final int startTs = 1790152566;
        final byte[] bytes = buildHrOnlyBytes(
                new byte[]{(byte) 0xDF, (byte) 0xCF, (byte) 0xFB}, 23, 7, 4, 8,
                startTs, new int[]{120, 121});
        // Record speed is uint16 LE at record bytes 4-5, in 0.1 km/h
        final int firstRecord = 7 + 1 + 3 + 23;
        bytes[firstRecord + 4] = (byte) 0xD0; // 464 → 46.4 km/h
        bytes[firstRecord + 5] = (byte) 0x01;

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(makeFileId(5), bytes);

        assertNotNull(track);
        final List<ActivityPoint> points = track.getAllPoints();
        assertEquals(2, points.size());
        assertEquals(46.4f / 3.6f, points.get(0).getSpeed(), 0.001f);
        assertEquals(121, points.get(1).getHeartRate());
        // A standstill is a measured zero, so the speed chart does not break there
        assertEquals(0f, points.get(1).getSpeed(), 0.001f);
    }

    // ---- freestyle v3 (signature FF BB; the byte after the signature is the record-count
    //      low byte and varies per workout — not a fixed 0x53). ----

    /** Build a freestyle-v3 DETAILS payload. 9-byte header: int16 nr | 2 pad | int32 ts |
     *  byte phase (0x7f); 4-byte records carrying HR at byte 0. */
    private static byte[] buildFreestyleV3Bytes(final int startTs, final int[] hrs) {
        final byte[] signature = {(byte) 0xFF, (byte) 0xBB};
        final int segmentHeaderSize = 9;
        final int recordSize = 4;
        final int dataSize = 7 + 1 + signature.length + segmentHeaderSize
                + hrs.length * recordSize + 4;
        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[7]);  // fileId placeholder
        buf.put((byte) 0);     // padding
        buf.put(signature);

        final byte[] hdr = new byte[segmentHeaderSize];
        final ByteBuffer hdrBuf = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        hdrBuf.putShort(0, (short) hrs.length); // int16 nr (parser reads getInt(0); offset 2-3 stay 0)
        hdrBuf.putInt(4, startTs);
        hdr[8] = (byte) 0x7f;  // phase
        buf.put(hdr);

        for (final int hr : hrs) {
            buf.put((byte) hr); // HR at byte 0
            buf.put((byte) 0);  // flags
            buf.put((byte) 0);  // reserved
            buf.put((byte) 0);  // reserved
        }

        final byte[] arr = buf.array();
        buf.putInt(CheckSums.getCRC32(arr, 0, arr.length - 4));
        return buf.array();
    }

    @Test
    public void testV3FreestyleHr() {
        final int startTs = 1748594392;
        // nr = 3 → the byte after FF BB is 0x03, NOT the old hard-coded 0x53.
        final byte[] bytes = buildFreestyleV3Bytes(startTs, new int[]{100, 150, 188});

        // sanity: third signature byte is the nr low byte, proving the generalized match
        assertEquals((byte) 0x03, bytes[10]);

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(3), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(startTs, records.get(0).ts);
        assertEquals(100, records.get(0).hr);
        assertEquals(150, records.get(1).hr);
        assertEquals(188, records.get(2).hr);
    }

    /// The Xiaomi Watch 5 records outdoor walks as version 9: the same walking layout as v8, but
    /// with 25-byte records and one extra field group flagged in the bitmap. Only the leading
    /// step nibble and heart rate are mapped.
    @Test
    public void testWalkingV9() {
        final byte[] bytes = buildBytes(9, new Segment(1787401873, new int[][]{
                {3, 111},
                {2, 107},
                {4, 90},
                {1, 122},
        }));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(9), bytes);

        assertNotNull(records);
        assertEquals(4, records.size());

        assertEquals(111, records.get(0).hr);
        assertEquals(107, records.get(1).hr);
        assertEquals(90, records.get(2).hr);
        assertEquals(122, records.get(3).hr);

        assertEquals(3, records.get(0).steps.intValue());
        assertEquals(1, records.get(3).steps.intValue());

        // one record per second from the segment start
        assertEquals(1787401873, records.get(0).ts);
        assertEquals(1787401876, records.get(3).ts);
    }

    /// The Smart Band 11 records outdoor walks as version 9 with the bitmap FF BF F8 BF FB BB BF,
    /// which flags the same field groups as the Watch 5 and uses the same layout.
    @Test
    public void testWalkingV9SmartBand11() {
        final byte[] bytes = buildBytes(9,
                new Segment(1787401873, new int[][]{{3, 111}, {2, 107}}),
                new Segment(1787402000, new int[][]{{4, 90}}));
        bytes[9] = (byte) 0xBF;

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(
                makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 9), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(111, records.get(0).hr);
        assertEquals(107, records.get(1).hr);
        assertEquals(90, records.get(2).hr);
        assertEquals(3, records.get(0).steps.intValue());
        assertEquals(1787402000, records.get(2).ts);
    }

    @Test
    public void testWalkingV9MissingFieldGroupIsRejected() {
        final byte[] bytes = buildBytes(9, new Segment(1787401873, new int[][]{{3, 111}}));
        bytes[9] = (byte) 0x7F; // high bit of the first nibble clear: that group is absent

        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 9), bytes));
    }

    /// Field groups alone are matched only for the walking subtype, since other sports can flag
    /// the same groups with a different layout.
    @Test
    public void testWalkingV9FieldGroupsFromAnotherSubtypeAreRejected() {
        final byte[] bytes = buildBytes(9, new Segment(1787401873, new int[][]{{3, 111}}));
        bytes[9] = (byte) 0xBF;

        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(9), bytes));
    }

    // ---- outdoor run/walk (subtype 0x16) v5 and v8, records sized from the bitmap ----

    private static final int SUBTYPE_OUTDOOR_WALKING_V2 = 0x16;

    private static XiaomiActivityFileId makeFileId(final int subtype, final int version) {
        return new XiaomiActivityFileId(new Date(1700000000000L), 0, TYPE_SPORTS, subtype, DETAIL_TYPE_DETAILS, version);
    }

    private static byte[] hex(final String s) {
        final String[] parts = s.split(" ");
        final byte[] out = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = (byte) Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    /// One segment of run/walk records: record count at header offset 4, start time at offset 8,
    /// 17-byte header in v5 and 27-byte header in v8. {@code recordCount} lets a test claim more
    /// records than it supplies.
    private static byte[] buildRunWalkBytes(final int version, final String bitmap, final int startTs,
                                            final int recordCount, final String... records) {
        return buildRunWalkSegments(version, bitmap, new RunWalkSegment(startTs, recordCount, records));
    }

    private static final class RunWalkSegment {
        final int startTs;
        final int recordCount;
        final String[] records;

        RunWalkSegment(final int startTs, final int recordCount, final String... records) {
            this.startTs = startTs;
            this.recordCount = recordCount;
            this.records = records;
        }
    }

    private static byte[] buildRunWalkSegments(final int version, final String bitmap, final RunWalkSegment... segments) {
        final byte[] bitmapBytes = hex(bitmap);
        final int headerSize = version == 5 ? 17 : 27;
        int dataSize = 7 + 1 + bitmapBytes.length + 4;
        for (final RunWalkSegment segment : segments) {
            dataSize += headerSize;
            for (final String record : segment.records) {
                dataSize += hex(record).length;
            }
        }
        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[7]);
        buf.put((byte) 0);
        buf.put(bitmapBytes);
        for (final RunWalkSegment segment : segments) {
            final byte[] header = new byte[headerSize];
            final ByteBuffer headerBuf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            headerBuf.putInt(4, segment.recordCount);
            headerBuf.putInt(8, segment.startTs);
            header[12] = (byte) 0x7f;
            buf.put(header);
            for (final String record : segment.records) {
                buf.put(hex(record));
            }
        }
        final byte[] arr = buf.array();
        buf.putInt(CheckSums.getCRC32(arr, 0, arr.length - 4));
        return buf.array();
    }

    // ---- Mi Watch Color Sport v1 (12-byte segment header: float height | int32 nr | int32 ts) ----

    /** Build a v1 DETAILS payload, one segment per entry of {@code segments} ({ts, records}),
     *  ending with the truncated empty-segment trailer the watch appends. */
    private static byte[] buildV1Bytes(final byte[] signature, final int recordSize, final Segment... segments) {
        int dataSize = 7 + 1 + signature.length + 8 + 4;
        for (final Segment segment : segments) {
            dataSize += 12 + segment.records.length * recordSize;
        }
        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[7]);  // fileId placeholder
        buf.put((byte) 0);     // padding
        buf.put(signature);
        for (final Segment segment : segments) {
            buf.putFloat(304.4f);
            buf.putInt(segment.records.length);
            buf.putInt(segment.startTs);
            for (final int[] record : segment.records) {
                for (int i = 0; i < recordSize; i++) {
                    buf.put((byte) record[i]);
                }
            }
        }
        buf.putFloat(304.4f);  // trailer: height + nr = 0, no timestamp
        buf.putInt(0);

        final byte[] arr = buf.array();
        buf.putInt(CheckSums.getCRC32(arr, 0, arr.length - 4));
        return buf.array();
    }

    /// Mi Band 9 Active outdoor run: the bitmap flags only HR, distance, cadence and pace, so
    /// each record is 5 bytes. Records taken from the run in #6875.
    @Test
    public void testRunWalkV5MiBand9ActiveRun() {
        final byte[] bytes = buildRunWalkBytes(5, "0C 0C 00 0C C0", 1790810050, 2,
                "78 42 8D 0E 02",
                "79 10 8D 0E 02");

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());
        assertEquals(1790810050, records.get(0).ts);
        assertEquals(1790810051, records.get(1).ts);
        assertEquals(120, records.get(0).hr);
        assertEquals(121, records.get(1).hr);
        assertEquals(Integer.valueOf(141), records.get(0).cadence);
        // distance 0x42 = 66 dm and 0x10 = 16 dm, averaged over the 2-record segment
        assertEquals(4.1f, records.get(0).speedMps, 0.0001f);
        assertEquals(4.1f, records.get(1).speedMps, 0.0001f);
        assertNull(records.get(0).steps);
        assertNull(records.get(0).stepLengthCm);
    }

    /// 13-byte walk records, two bitmaps that differ only in which values of a group are valid.
    @Test
    public void testRunWalkV5FullRecords() {
        for (final String bitmap : new String[]{"FF CF F8 BF FF", "FF CF B8 BF FF"}) {
            final byte[] bytes = buildRunWalkBytes(5, bitmap, 1738174692, 1,
                    "12 68 00 0F 4D 00 00 00 00 00 7A 78 02");

            final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes);

            assertNotNull(bitmap, records);
            assertEquals(bitmap, 1, records.size());
            assertEquals(bitmap, 104, records.get(0).hr);
            assertEquals(bitmap, Integer.valueOf(2), records.get(0).steps);
            assertEquals(bitmap, Integer.valueOf(122), records.get(0).cadence);
            // distance 0x0F = 15 dm
            assertEquals(bitmap, 1.5f, records.get(0).speedMps, 0.0001f);
            assertEquals(bitmap, Integer.valueOf(77), records.get(0).stepLengthCm);
            assertEquals(bitmap, Integer.valueOf(1), records.get(0).calories);
        }
    }

    /// Interval run: one second of a work bout (147 spm) and one of a recovery jog (117 spm), from
    /// a captured run. Step length reaches the track point in mm.
    @Test
    public void testRunWalkV5StepLength() {
        final byte[] bytes = buildRunWalkBytes(5, "FF CF F8 BF FF", 1794414418, 2,
                "03 9A 00 51 52 00 00 00 00 00 93 F6 01",
                "02 87 00 00 3F 00 00 00 00 00 75 87 02");
        final XiaomiActivityFileId fileId = makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5);

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(fileId, bytes);

        assertNotNull(records);
        assertEquals(Integer.valueOf(82), records.get(0).stepLengthCm);
        assertEquals(Integer.valueOf(63), records.get(1).stepLengthCm);

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(fileId, bytes);
        assertNotNull(track);
        assertEquals(820, track.getAllPoints().get(0).getStepLength());
        assertEquals(630, track.getAllPoints().get(1).getStepLength());
        assertTrue(track.getSplits().isEmpty());
    }

    private static final String KILOMETRE_BITMAP = "FF CF F8 BF FF";
    private static final String[] KILOMETRE_RECORDS = {
            "13 9A 00 0A 52 00 00 00 00 00 93 F6 01",  // 1 kcal, 10 dm
            "23 9A 80 14 52 00 00 00 00 00 93 F6 01",  // 2 kcal, 20 dm, kilometre reached
            "13 9A 00 1E 52 00 00 00 00 00 93 F6 01",  // 1 kcal, 30 dm
    };

    /// Each kilometre flag closes a split, and the records after the last flag form one more.
    @Test
    public void testRunWalkV5KilometreSplits() {
        final byte[] bytes = buildRunWalkBytes(5, KILOMETRE_BITMAP, 1794414418, 3, KILOMETRE_RECORDS);
        final XiaomiActivityFileId fileId = makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5);

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(fileId, bytes);
        assertNotNull(records);
        assertEquals(Integer.valueOf(2), records.get(1).calories);
        assertEquals(Integer.valueOf(3), records.get(1).steps);
        assertTrue(records.get(1).kilometreReached);
        assertFalse(records.get(0).kilometreReached);

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(fileId, bytes);
        assertNotNull(track);
        assertKilometreSplits(track);
    }

    @Test
    public void testMergeOntoTrackAddsKilometreSplits() {
        final byte[] bytes = buildRunWalkBytes(5, KILOMETRE_BITMAP, 1794414418, 3, KILOMETRE_RECORDS);
        final ActivityTrack track = new ActivityTrack();
        track.addTrackPoint(new ActivityPoint(new Date(1794414418 * 1000L)));

        WorkoutDetailsParser.mergeOntoTrack(track, makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes);

        assertKilometreSplits(track);
    }

    private static void assertKilometreSplits(final ActivityTrack track) {
        assertEquals(2, track.getSplits().size());
        final ActivityTrack.SplitInfo first = track.getSplits().get(0);
        assertEquals(1794414418L, first.startTimeSec);
        assertEquals(Long.valueOf(1794414420L), first.endTimeSec);
        assertEquals(2.0, first.totalTimerTimeSec, 0.0001);
        assertEquals(2.0, first.totalElapsedTimeSec, 0.0001);
        assertEquals(3.0, first.totalDistanceMeters, 0.0001);
        assertEquals(1.5, first.avgSpeedMps, 0.0001);
        assertEquals(Long.valueOf(3), first.totalCalories);
        final ActivityTrack.SplitInfo second = track.getSplits().get(1);
        assertEquals(1794414420L, second.startTimeSec);
        assertEquals(3.0, second.totalDistanceMeters, 0.0001);
        assertEquals(Long.valueOf(1), second.totalCalories);
    }

    /// 35 cm is the band's floor, written for whole runs where it has no estimate.
    @Test
    public void testRunWalkV5StepLengthFloorIsNoValue() {
        final byte[] bytes = buildRunWalkBytes(5, "FF CF B8 BF FF", 1749583000, 1,
                "03 9A 00 1C 23 00 00 00 00 00 99 B4 01");
        final XiaomiActivityFileId fileId = makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5);

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(fileId, bytes);

        assertNotNull(records);
        assertNull(records.get(0).stepLengthCm);
        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(fileId, bytes);
        assertNotNull(track);
        assertEquals(-1, track.getAllPoints().get(0).getStepLength());
    }

    /// The distance and cadence nibbles of this bitmap are B: present, with the first value bit
    /// clear. The capture it comes from has real cadence and distance there, so both are read.
    @Test
    public void testRunWalkV5BNibbleGroupsAreRead() {
        final byte[] bytes = buildRunWalkBytes(5, "DF CB B8 BB FF", 1747477626, 1,
                "02 68 00 10 00 00 00 00 00 00 99 00 00");

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes);

        assertNotNull(records);
        assertEquals(104, records.get(0).hr);
        assertEquals(Integer.valueOf(153), records.get(0).cadence);
        assertEquals(1.6f, records.get(0).speedMps, 0.0001f);
    }

    /// A record without a pace takes the mean distance of the 5 records centred on it. Records
    /// with a pace follow its shape, scaled once per segment so the segment's speeds add up to
    /// its distance. The second segment gets its own scale.
    @Test
    public void testRunWalkSpeedIsPaceScaledToDistanceWithinSegment() {
        final byte[] bytes = buildRunWalkSegments(5, "0C 0C 00 0C C0",
                new RunWalkSegment(1790810050, 5,
                        "78 1E 8D 90 01",  // 30 dm, 400 s/km
                        "78 1E 8D 90 01",  // 30 dm, 400 s/km
                        "78 00 8D 00 00",  // 0 dm, no pace
                        "78 3C 8D C8 00",  // 60 dm, 200 s/km
                        "78 1E 8D 90 01"), // 30 dm, 400 s/km
                new RunWalkSegment(1790810100, 2,
                        "78 0A 8D E8 03",  // 10 dm, 1000 s/km
                        "78 0A 8D E8 03"));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes);

        assertNotNull(records);
        assertEquals(7, records.size());
        // (30 + 30 + 0 + 60 + 30) dm / 5
        assertEquals(3.0f, records.get(2).speedMps, 0.0001f);
        // the segment covers 15 m, 12 m of it left for the paced records, whose 1000 / pace
        // sums to 12.5 m: scale 0.96
        assertEquals(2.4f, records.get(0).speedMps, 0.0001f);
        assertEquals(2.4f, records.get(1).speedMps, 0.0001f);
        assertEquals(4.8f, records.get(3).speedMps, 0.0001f);
        assertEquals(2.4f, records.get(4).speedMps, 0.0001f);
        assertEquals(1.0f, records.get(5).speedMps, 0.0001f);
        assertEquals(1.0f, records.get(6).speedMps, 0.0001f);
        assertEquals(1790810100, records.get(5).ts);
    }

    /// 8-byte records: groups 5 and 6 absent.
    @Test
    public void testRunWalkV5WithoutReservedGroups() {
        final byte[] bytes = buildRunWalkBytes(5, "EC CC C0 0C C0", 1700002000, 1,
                "03 9B 00 08 62 AA 68 01");

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes);

        assertNotNull(records);
        assertEquals(155, records.get(0).hr);
        assertEquals(Integer.valueOf(170), records.get(0).cadence);
        assertEquals(0.8f, records.get(0).speedMps, 0.0001f);
        assertEquals(Integer.valueOf(98), records.get(0).stepLengthCm);
    }

    /// v8 adds four 2-byte groups. The walking, outdoor running and outdoor walking bitmaps all
    /// flag every group present, so each gives 21-byte records.
    @Test
    public void testRunWalkV8() {
        for (final String bitmap : new String[]{
                "FF CF F8 BF FB BB BF",
                "FF CF FA BF FB BF FF",
                "DF CB F8 BB FB BB BF",
        }) {
            final byte[] bytes = buildRunWalkBytes(8, bitmap, 1767527042, 2,
                    "02 63 00 0F 4D 00 00 00 00 00 7A 78 02 00 00 00 00 00 00 00 00",
                    "03 67 00 10 4D 00 00 00 00 00 7B 70 02 00 00 00 00 00 00 00 00");

            final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 8), bytes);

            assertNotNull(bitmap, records);
            assertEquals(bitmap, 2, records.size());
            assertEquals(bitmap, 99, records.get(0).hr);
            assertEquals(bitmap, 103, records.get(1).hr);
            assertEquals(bitmap, Integer.valueOf(3), records.get(1).steps);
            assertEquals(bitmap, Integer.valueOf(123), records.get(1).cadence);
            assertEquals(bitmap, Integer.valueOf(77), records.get(1).stepLengthCm);
            // pace 624 s/km, scaled so the two records cover their 15 + 16 dm
            assertEquals(bitmap, 1.5599f, records.get(1).speedMps, 0.0001f);
            assertEquals(bitmap, 1767527043, records.get(1).ts);
        }
    }

    /// Treadmill runs from some bands flag fewer values valid (FF FB 8B FF) with the same groups
    /// present, so the records keep the FF FF 8B FF layout.
    @Test
    public void testTreadmillV6WithFewerValidValues() {
        final byte[] bytes = buildBytes(6, new Segment(1755619911, new int[][]{
                {2, 88, 15, 82, 140, 520},
                {2, 88, 18, 82, 141, 516},
        }));
        bytes[9] = (byte) 0xFB;

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(0x03, 6), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());
        assertEquals(88, records.get(0).hr);
        assertEquals(Integer.valueOf(140), records.get(0).cadence);
        assertEquals(1.6436f, records.get(0).speedMps, 0.0001f);

        assertNull("other sports keep the exact bitmap", WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_RUNNING, 6), bytes));
    }

    /// A bitmap that flags the same groups present as a known one, with other values marked
    /// valid, keeps that sport's layout. Records carry HR at byte 1.
    @Test
    public void testValidFlagVariantsKeepTheSportLayout() {
        final Object[][] cases = {
                // subtype, version, bitmap, segment header size, record size, nr offset, ts offset
                {0x17, 3, "DF CB FB", 17, 7, 4, 8},
                {0x17, 5, "DF CB FB", 23, 7, 4, 8},
                {0x0B, 3, "FF FB", 9, 3, 0, 4},
                {0x07, 6, "DF BB BB BB", 13, 9, 0, 4},
        };
        for (final Object[] c : cases) {
            final String label = c[0] + " v" + c[1] + " " + c[2];
            final byte[] bytes = buildHrOnlyBytes(hex((String) c[2]), (int) c[3], (int) c[4], (int) c[5], (int) c[6],
                    1751136604, new int[]{130, 141});

            final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId((int) c[0], (int) c[1]), bytes);

            assertNotNull(label, records);
            assertEquals(label, 2, records.size());
            assertEquals(label, 141, records.get(1).hr);
            assertNull(label, WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_RUNNING, (int) c[1]), bytes));
        }
    }

    @Test
    public void testFreestyleV3ValidFlagVariant() {
        final byte[] bytes = buildFreestyleV3Bytes(1748594392, new int[]{100, 150});
        bytes[9] = (byte) 0xBF;

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(0x08, 3), bytes);

        assertNotNull(records);
        assertEquals(150, records.get(1).hr);
        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_RUNNING, 3), bytes));
    }

    @Test
    public void testRowingV4ValidFlagVariant() {
        final byte[] bytes = buildBytes(4, new Segment(1700004000, new int[][]{
                {120, 0, 28},
                {125, 0, 30},
        }, 0x81, 12));
        bytes[9] = (byte) 0xFB;

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(0x0D, 4), bytes);

        assertNotNull(records);
        assertEquals(125, records.get(1).hr);
        assertEquals(Integer.valueOf(30), records.get(1).cadence);
        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_RUNNING, 4), bytes));
    }

    @Test
    public void testRunWalkSegmentClaimingMoreRecordsThanPresentIsRejected() {
        final byte[] bytes = buildRunWalkBytes(5, "0C 0C 00 0C C0", 1790810050, 3,
                "78 42 8D 0E 02",
                "79 10 8D 0E 02");

        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes));
    }

    @Test
    public void testRunWalkTrailingBytesAreRejected() {
        final byte[] bytes = buildRunWalkBytes(5, "0C 0C 00 0C C0", 1790810050, 1,
                "78 42 8D 0E 02",
                "79 10");

        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(SUBTYPE_OUTDOOR_WALKING_V2, 5), bytes));
    }

    @Test
    public void testV1OutdoorCycling() {
        final byte[] bytes = buildV1Bytes(new byte[]{(byte) 0xCC, (byte) 0xF0}, 3,
                new Segment(1791113889, new int[][]{{0, 120, 0x00}, {1, 117, 0x41}}),
                new Segment(1791116387, new int[][]{{0, 130, 0x02}}));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(1), bytes);

        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(1791113889, records.get(0).ts);
        assertEquals(120, records.get(0).hr);
        assertEquals(1791113890, records.get(1).ts);
        assertEquals(117, records.get(1).hr);
        // a pause starts a new segment with its own timestamp
        assertEquals(1791116387, records.get(2).ts);
        assertEquals(130, records.get(2).hr);
    }

    @Test
    public void testV1OutdoorWalking() {
        final byte[] bytes = buildV1Bytes(new byte[]{(byte) 0xEC, (byte) 0xFC}, 4,
                new Segment(1791041316, new int[][]{{0x00, 92, 0x00, 0x00}, {0x12, 90, 0x41, 0x0d}}));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(1), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());
        assertEquals(92, records.get(0).hr);
        assertEquals(0, records.get(0).steps.intValue());
        assertEquals(90, records.get(1).hr);
        // low nibble = steps, high nibble = calories
        assertEquals(2, records.get(1).steps.intValue());
    }

    /// v1 records carry the height change per second: bit 6 set = up, bits 0-5 = dm, bit 7 a
    /// whole kilometre. The altitude adds up from the segment header and restarts at the next
    /// segment's header after a pause.
    @Test
    public void testV1Altitude() {
        final byte[] bytes = buildV1Bytes(new byte[]{(byte) 0xCC, (byte) 0xF0}, 3,
                new Segment(1791113889, new int[][]{{0, 120, 0x45}, {0, 121, 0x03}, {0, 122, 0xC1}}),
                new Segment(1791116387, new int[][]{{0, 130, 0x0A}}));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(makeFileId(1), bytes);

        assertNotNull(records);
        assertEquals(4, records.size());
        assertEquals(304.9f, records.get(0).altitude, 0.001f); // 304.4 + 0.5
        assertEquals(304.6f, records.get(1).altitude, 0.001f); // - 0.3
        assertEquals(304.7f, records.get(2).altitude, 0.001f); // + 0.1, kilometre bit ignored
        assertEquals(303.4f, records.get(3).altitude, 0.001f); // new segment: 304.4 - 1.0
    }

    @Test
    public void testV1AltitudeMergedOntoGpsTrack() {
        final byte[] bytes = buildV1Bytes(new byte[]{(byte) 0xEC, (byte) 0xFC}, 4,
                new Segment(1791041316, new int[][]{{0x02, 92, 0x45, 0x0d}}));
        final ActivityTrack track = new ActivityTrack();
        final ActivityPoint gpsPoint = new ActivityPoint(new Date(1791041316000L));
        gpsPoint.setLocation(new GPSCoordinate(7.65, 47.66));
        track.addTrackPoint(gpsPoint);

        WorkoutDetailsParser.mergeOntoTrack(track, makeFileId(1), bytes);

        assertEquals(304.9, gpsPoint.getAltitude(), 0.001);
        assertEquals(92, gpsPoint.getHeartRate());
    }

    // ---- Smart Band 10 Pro and Redmi Watch 2 Lite layouts, real records ----

    private static final int SUBTYPE_OUTDOOR_WALKING_V1 = 0x02;
    private static final int SUBTYPE_TREADMILL = 0x03;
    private static final int SUBTYPE_JUMP_ROPING = 0x0E;

    /** fileId placeholder, padding, {@code bitmap}, then each segment as header + records, and
     *  the CRC32. */
    private static byte[] buildRaw(final String bitmap, final String... segments) {
        final ByteBuffer buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(new byte[8]);
        buf.put(hex(bitmap));
        for (final String segment : segments) {
            buf.put(hex(segment));
        }
        final int size = buf.position() + 4;
        final byte[] arr = java.util.Arrays.copyOf(buf.array(), size);
        ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN).putInt(size - 4, CheckSums.getCRC32(arr, 0, size - 4));
        return arr;
    }

    /// Redmi Watch 2 Lite walk: bitmap EC CC flags the same four groups as EC FC, with fewer of
    /// them marked valid. Records taken from the walk in #7422.
    @Test
    public void testV1OutdoorWalkingFewerValidValues() {
        final byte[] bytes = buildV1Bytes(new byte[]{(byte) 0xEC, (byte) 0xCC}, 4,
                new Segment(1795414992, new int[][]{{0x02, 0x6f, 0x00, 0x0d}, {0x02, 0x70, 0x00, 0x0d}}));

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(
                makeFileId(SUBTYPE_OUTDOOR_WALKING_V1, 1), bytes);

        assertNotNull(records);
        assertEquals(2, records.size());
        assertEquals(111, records.get(0).hr);
        assertEquals(112, records.get(1).hr);
        assertEquals(2, records.get(1).steps.intValue());
        assertEquals(0, records.get(1).calories.intValue());
        assertEquals(13, records.get(0).distanceDm.intValue());
        assertEquals(1.3f, records.get(1).speedMps, 0.001f);

        // the field groups only identify the layout for the sport they were seen on
        assertNull(WorkoutDetailsParser.parseBytes(makeFileId(1), bytes));
    }

    /// Smart Band 10 Pro weightlifting, 14 Nov 2026 (#7333): each set is an 0xa1 segment and a
    /// short 0x20 tail that ends in a pause, then nothing is recorded during the rest. Headers
    /// from the capture, records shortened to two and one.
    @Test
    public void testFreestyleV4Sets() {
        final byte[] bytes = buildRaw("FF BB",
                "02 00 00 00 5C 26 17 6B A1 02 00 00 00", "6E 01 00 00", "70 00 00 00",
                "01 00 00 00 5F 26 17 6B 20 01 00 00 00", "72 01 00 00",
                "02 00 00 00 CB 26 17 6B A1 02 00 00 00", "68 00 00 00", "6A 01 00 00",
                "01 00 00 00 CE 26 17 6B 20 01 00 00 00", "6C 00 00 00",
                "00 00 00 00 D0 26 17 6B A1 00 00 00 00");
        final XiaomiActivityFileId fileId = makeFileId(0x08, 4);

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(fileId, bytes);
        assertNotNull(records);
        assertEquals(6, records.size());
        assertEquals(110, records.get(0).hr);
        assertEquals(1, records.get(0).calories.intValue());

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(fileId, bytes);
        assertNotNull(track);
        assertEquals(2, track.getSegments().size());
        assertEquals(3, track.getSegments().get(0).size());
        assertEquals(3, track.getSegments().get(1).size());
        for (final ActivityTrack.SegmentInfo info : track.getSegmentInfos()) {
            assertEquals(ActivityTrack.SegmentIntensity.ACTIVE, info.getIntensity());
        }
    }

    /// Smart Band 10 Pro treadmill: four records from the 18 Nov 2026 run in #7333.
    @Test
    public void testTreadmillV9() {
        final byte[] bytes = buildRaw("FF FF 8B FF BB BF",
                "04 00 00 00 00 10 FE 6A 20 06 00 00 00 04 00 00 00 86 02",
                "02 85 10 4F 00 00 40 00 00 75 86 02 00 00 48 00 39 00",
                "03 84 13 4F 00 00 40 00 00 75 86 02 00 00 48 00 3A 00",
                "02 85 10 4F 00 00 40 00 00 75 86 02 00 00 49 00 3A 00",
                "02 85 10 4F 00 00 40 00 00 75 86 02 00 00 49 00 3A 00");

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(
                makeFileId(SUBTYPE_TREADMILL, 9), bytes);

        assertNotNull(records);
        assertEquals(4, records.size());
        assertEquals(0x6AFE1000, records.get(0).ts);
        assertEquals(0x6AFE1003, records.get(3).ts);
        assertEquals(133, records.get(0).hr);
        assertEquals(132, records.get(1).hr);
        assertEquals(3, records.get(1).steps.intValue());
        assertEquals(19, records.get(1).distanceDm.intValue());
        assertEquals(117, records.get(0).cadence.intValue());
        assertEquals(646, records.get(0).paceSecPerKm.intValue());
        // 67 dm over the four seconds, shaped by the constant pace
        assertEquals(6.7f / 4, records.get(0).speedMps, 0.001f);
    }

    /// Smart Band 10 Pro jump rope: a set and the rest after it, records from the 14 Nov 2026
    /// workout in #7333. Each segment becomes an interval.
    @Test
    public void testJumpRopeV6Sets() {
        final byte[] bytes = buildRaw("FF FB FF",
                "02 00 00 00 9C A0 F8 6A 81 02 00 00 00",
                "7D 00 9A 00 00 01",
                "7B 01 9A 00 00 01",
                "01 00 00 00 9E A0 F8 6A 82 00 00 00 00",
                "8F 00 00 00 00 00");
        final XiaomiActivityFileId fileId = makeFileId(SUBTYPE_JUMP_ROPING, 6);

        final List<WorkoutDetailRecord> records = WorkoutDetailsParser.parseBytes(fileId, bytes);
        assertNotNull(records);
        assertEquals(3, records.size());
        assertEquals(125, records.get(0).hr);
        assertEquals(154, records.get(0).cadence.intValue());
        assertEquals(1, records.get(1).calories.intValue());
        assertEquals(143, records.get(2).hr);

        final ActivityTrack track = new WorkoutDetailsParser().getActivityTrack(fileId, bytes);
        assertNotNull(track);
        assertEquals(2, track.getSegments().size());
        assertEquals(ActivityTrack.SegmentIntensity.ACTIVE, track.getSegmentInfos().get(0).getIntensity());
        assertEquals(ActivityTrack.SegmentIntensity.REST, track.getSegmentInfos().get(1).getIntensity());
    }

    // ---- pool swimming v3 (subtype 0x09, new format with lap/rest blocks) ----

    /**
     * Build a pool swimming binary payload.
     * Structure:
     * - bytes 0-6: fileId (uint32 LE timestamp + 3 bytes sport encoding)
     * - byte 7: 0x00 padding
     * - bytes 8-14: pool header (0xFF 0xFE 0x1F + 4 zeros)
     * - bytes 15-18: first lap start timestamp (LE uint32, same as workout start)
     * - byte 19: 0x00
     * - swim-lap and rest blocks (variable)
     * - last 4 bytes: CRC32
     *
     * Lap block (72 bytes): lap_end_ts(4) + swim_style(1) + uint16_zeros(2) +
     *                       stroke_count(1) + metadata_zeros(48) + hr_bytes(15) + flag(1)
     * Rest block (10 bytes): rest_ts(4) + 0x01 + 5_zeros(5)
     */
    private static byte[] buildPoolSwimmingBytes(final int startTs, final PoolSwimmingSegment... segments) {
        int dataSize = 7 + 1 + 7 + 4 + 1 + 4; // header + CRC
        for (final PoolSwimmingSegment seg : segments) {
            for (final PoolSwimmingBlock block : seg.blocks) {
                dataSize += block.isRest ? 10 : 72;
            }
        }

        final ByteBuffer buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN);

        // FileId: uint32 LE start_ts + 3 bytes sport encoding
        buf.putInt(startTs);
        buf.put(new byte[3]); // sport encoding (zeros for test)

        // Padding
        buf.put((byte) 0);

        // Pool header: 0xFF 0xFE 0x1F + 4 zeros
        buf.put((byte) 0xFF);
        buf.put((byte) 0xFE);
        buf.put((byte) 0x1F);
        buf.put(new byte[4]);

        // First lap start timestamp
        buf.putInt(startTs);

        // Separator
        buf.put((byte) 0);

        // Blocks
        for (final PoolSwimmingSegment seg : segments) {
            for (final PoolSwimmingBlock block : seg.blocks) {
                if (block.isRest) {
                    // Rest block: ts(4) + 0x01 + 5 zeros
                    buf.putInt(block.ts);
                    buf.put((byte) 0x01);
                    buf.put(new byte[5]);
                } else {
                    // Lap block: ts(4) + swim_style(1) + uint16(2) + stroke_count(1) +
                    //           metadata(48) + hr_bytes(15) + flag(1)
                    buf.putInt(block.ts);
                    buf.put((byte) 0x01); // swim style
                    buf.put(new byte[2]); // uint16 zeros
                    buf.put((byte) block.strokeCount);
                    buf.put(new byte[48]); // metadata zeros
                    for (int i = 0; i < 15; i++) {
                        buf.put((byte) block.hrValue);
                    }
                    buf.put((byte) 0); // flag
                }
            }
        }

        final byte[] arr = buf.array();
        buf.putInt(CheckSums.getCRC32(arr, 0, arr.length - 4));

        return buf.array();
    }

    private static final class PoolSwimmingSegment {
        final PoolSwimmingBlock[] blocks;

        PoolSwimmingSegment(final PoolSwimmingBlock... blocks) {
            this.blocks = blocks;
        }
    }

    private static final class PoolSwimmingBlock {
        final int ts;              // block end timestamp
        final int strokeCount;     // for lap blocks
        final int hrValue;         // for lap blocks: HR bpm value (e.g., 100, 110)
        final boolean isRest;      // true for rest, false for swim

        PoolSwimmingBlock(final int ts, final int strokeCount, final int hrValue) {
            this.ts = ts;
            this.strokeCount = strokeCount;
            this.hrValue = hrValue;
            this.isRest = false;
        }

        PoolSwimmingBlock(final int ts) {
            this.ts = ts;
            this.strokeCount = 0;
            this.hrValue = 0;
            this.isRest = true;
        }
    }

    private static XiaomiActivityFileId makePoolSwimmingFileId(final int startTs) {
        return new XiaomiActivityFileId(
                new Date((long) startTs * 1000),
                0,
                TYPE_SPORTS,
                0x09, // SPORTS_POOL_SWIMMING
                DETAIL_TYPE_DETAILS,
                3     // version 3
        );
    }

    @Test
    public void testPoolSwimming() {
        // Pool swimming with 2 swim laps, no rest between them
        final int startTs = 1000000;
        final int lap1EndTs = startTs + 48;  // 48 seconds
        final int lap2EndTs = lap1EndTs + 36; // +36 seconds

        final byte[] bytes = buildPoolSwimmingBytes(startTs,
                new PoolSwimmingSegment(
                        new PoolSwimmingBlock(lap1EndTs, 50, 100),  // 50 strokes, HR=100 bpm
                        new PoolSwimmingBlock(lap2EndTs, 45, 110)   // 45 strokes, HR=110 bpm
                ));

        final List<WorkoutDetailRecord> records =
                WorkoutDetailsParser.parseBytes(makePoolSwimmingFileId(startTs), bytes);

        assertNotNull(records);
        assertFalse(records.isEmpty());

        // Should have 2 segmentStart records (one per lap)
        long activeCount = records.stream()
                .filter(r -> ActivityTrack.SegmentIntensity.ACTIVE.equals(r.segmentIntensity))
                .count();
        assertEquals(2, activeCount);

        // Verify stroke counts
        final WorkoutDetailRecord rec1 = records.stream()
                .filter(r -> r.segmentIntensity == ActivityTrack.SegmentIntensity.ACTIVE)
                .findFirst().orElse(null);
        assertNotNull(rec1);
        assertEquals(Integer.valueOf(50), rec1.segmentStrokes);

        // Verify HR records are present and within valid range [60, 220]
        long hrRecordsInRange = records.stream()
                .filter(r -> r.hr >= 60 && r.hr <= 220)
                .count();
        assertTrue("At least some HR records should be in range [60,220]", hrRecordsInRange > 0);

        // Verify HR values match what we put in the blocks
        final List<Integer> hrValues = records.stream()
                .map(r -> r.hr)
                .distinct()
                .sorted()
                .toList();
        assertTrue("HR values should include 100 and 110", hrValues.contains(100) && hrValues.contains(110));

        // Verify HR timestamps are within the correct lap boundaries
        assertTrue("Lap 1 HR should precede lap 1 end",
                records.stream().filter(r -> r.hr == 100).allMatch(r -> r.ts < lap1EndTs));
        assertTrue("Lap 2 HR should start at or after lap 1 end",
                records.stream().filter(r -> r.hr == 110).allMatch(r -> r.ts >= lap1EndTs));
    }

    @Test
    public void testPoolSwimmingWithRest() {
        // Pool swimming: 1 swim lap + 1 rest block + 1 swim lap.
        // Real data shows rest blocks carry the same timestamp as the preceding swim block.
        final int startTs = 1000000;
        final int lap1EndTs = startTs + 45;
        final int lap2EndTs = lap1EndTs + 70;  // includes ~30s rest + ~40s swim

        final byte[] bytes = buildPoolSwimmingBytes(startTs,
                new PoolSwimmingSegment(
                        new PoolSwimmingBlock(lap1EndTs, 48, 95),    // Lap 1: 48 strokes, HR=95
                        new PoolSwimmingBlock(lap1EndTs),             // Rest block (same ts as preceding swim)
                        new PoolSwimmingBlock(lap2EndTs, 52, 105)    // Lap 2: 52 strokes, HR=105
                ));

        final List<WorkoutDetailRecord> records =
                WorkoutDetailsParser.parseBytes(makePoolSwimmingFileId(startTs), bytes);

        assertNotNull(records);
        assertFalse(records.isEmpty());

        // Should have 2 active and 1 rest segment
        long activeCount = records.stream()
                .filter(r -> ActivityTrack.SegmentIntensity.ACTIVE.equals(r.segmentIntensity))
                .count();
        long restCount = records.stream()
                .filter(r -> ActivityTrack.SegmentIntensity.REST.equals(r.segmentIntensity))
                .count();
        assertEquals(2, activeCount);
        assertEquals(1, restCount);

        // Verify stroke counts for active segments
        final List<Integer> strokeCounts = records.stream()
                .filter(r -> r.segmentIntensity == ActivityTrack.SegmentIntensity.ACTIVE)
                .map(r -> r.segmentStrokes)
                .toList();
        assertTrue("Should have 2 stroke counts", strokeCounts.size() >= 2);
        assertTrue("Stroke counts should include 48 and 52", strokeCounts.contains(48) && strokeCounts.contains(52));

        // Verify HR timestamps are within the correct lap boundaries
        assertTrue("Lap 1 HR should precede lap 1 end",
                records.stream().filter(r -> r.hr == 95).allMatch(r -> r.ts < lap1EndTs));
        assertTrue("Lap 2 HR should start at or after lap 1 end",
                records.stream().filter(r -> r.hr == 105).allMatch(r -> r.ts >= lap1EndTs));
    }
}
