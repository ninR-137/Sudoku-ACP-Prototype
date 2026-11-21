package com.example.v2_sudoku_acp_android;

import android.graphics.Bitmap;
import android.util.Log;

import org.opencv.android.Utils;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfPoint;
import org.opencv.core.Point;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

// Reads 16x16 and 25x25 boards, where a cell can hold a two-digit number (10 to n).
// Kept separate from SudokuOcr so work on large grids cannot change how 9x9 boards are read.
// Follows docs/sudoku-app-handoff.md: the existing 0-9 model reads each digit separately, and
// the two are combined into the most likely number that is valid on an n x n board.
public class LargeGridOcr {
    private static final String TAG = "LargeGridOcr";

    // Minimum grey-level gap between a blob and the surrounding paper for it to count as ink
    private static final double MIN_INK_CONTRAST = 40.0;
    // Minimum blob height as a fraction of the cell height
    private static final double MIN_DIGIT_HEIGHT_RATIO = 0.25;
    // Width of the frame blanked on each cell edge to hide grid lines
    private static final int BORDER_BAND = 6;
    // A blob that starts at the blanked frame and runs this far along that edge is a grid line
    private static final double GRID_LINE_SPAN_RATIO = 0.9;
    // A second blob is the other digit of the number only if it is at least this tall relative
    // to the first, and overlaps it vertically by this fraction of the shorter one
    private static final double PARTNER_HEIGHT_RATIO = 0.6;
    private static final double PARTNER_VERTICAL_OVERLAP = 0.5;
    // Pieces overlapping horizontally by this fraction of the narrower one are one digit drawn in
    // separate strokes
    private static final double MERGE_OVERLAP = 0.5;
    // A single blob wider than this (width / height) may be two touching digits, so both
    // readings are tried. Wide single digits ("0", "4") reach about 0.8.
    private static final double WIDE_RATIO = 0.9;
    // Below this per-digit strength the cell is shown as unreadable (same cutoff as DigitRecognizer)
    private static final double MIN_STRENGTH = 0.30;

    private final DigitRecognizer digitRecognizer;

    public LargeGridOcr(DigitRecognizer digitRecognizer) {
        this.digitRecognizer = digitRecognizer;
    }

    // One way to read a cell: the value, how sure the model is per digit, and the model inputs
    private static final class Reading {
        final int value;
        final double strength;
        final List<Mat> digits;

        Reading(int value, double strength, List<Mat> digits) {
            this.value = value;
            this.strength = strength;
            this.digits = digits;
        }

        void release() {
            for (Mat d : digits) d.release();
        }
    }

    // Same result format as SudokuOcr: per cell the value, SudokuOcr.EMPTY or SudokuOcr.UNREADABLE
    public SudokuOcr.Result readBoard(Mat grayBoard, int n) {
        SudokuOcr.Result result = new SudokuOcr.Result(n * n);

        Mat fullImage = new Mat();
        Core.normalize(grayBoard, fullImage, 0, 255, Core.NORM_MINMAX);

        int cellW = fullImage.cols() / n;
        int cellH = fullImage.rows() / n;
        int insetX = (int) (cellW * 0.05);
        int insetY = (int) (cellH * 0.05);

        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                int index = r * n + c;

                Rect cellRoi = new Rect(
                        (c * cellW) + insetX,
                        (r * cellH) + insetY,
                        cellW - (2 * insetX),
                        cellH - (2 * insetY)
                );

                Mat cellMat = new Mat(fullImage, cellRoi);
                readCell(cellMat, index, n, result);
                cellMat.release();
            }
        }

        fullImage.release();
        return result;
    }

    private void readCell(Mat cell, int index, int n, SudokuOcr.Result result) {
        Mat thresh = binarize(cell);
        List<Rect> blobs = findDigitBlobs(thresh, cell, index);

        if (blobs.isEmpty() || inkContrast(cell, thresh, blobs) < MIN_INK_CONTRAST) {
            result.values[index] = SudokuOcr.EMPTY;
            thresh.release();
            return;
        }

        // Each blob is a digit; a single wide blob may also be two touching digits
        List<List<Rect>> options = new ArrayList<>();
        options.add(blobs);
        if (blobs.size() == 1) {
            List<Rect> split = splitWideBlob(thresh, blobs.get(0));
            if (split != null) options.add(split);
        }

        Reading best = null;
        for (List<Rect> digitRects : options) {
            Reading reading = read(thresh, digitRects, n);
            if (reading == null) continue;
            if (best == null || reading.strength > best.strength) {
                if (best != null) best.release();
                best = reading;
            } else {
                reading.release();
            }
        }
        thresh.release();

        if (best == null) {
            result.values[index] = SudokuOcr.UNREADABLE;
            return;
        }

        Log.d(TAG, "cell=" + index + " blobs=" + blobs.size() + " options=" + options.size()
                + " value=" + best.value
                + " strength=" + String.format(Locale.US, "%.3f", best.strength));

        result.values[index] = best.strength >= MIN_STRENGTH ? best.value : SudokuOcr.UNREADABLE;
        result.cellImages[index] = debugImage(best.digits);
        best.release();
    }

    // Formats each digit for the model and decodes them; null if the digits form no valid number
    private Reading read(Mat thresh, List<Rect> digitRects, int n) {
        List<Mat> digits = new ArrayList<>();
        float[][] probs = new float[digitRects.size()][];
        for (int i = 0; i < digitRects.size(); i++) {
            Mat digit = toMnist(thresh, digitRects.get(i));
            digits.add(digit);
            Bitmap bitmap = Bitmap.createBitmap(28, 28, Bitmap.Config.ARGB_8888);
            Utils.matToBitmap(digit, bitmap);
            probs[i] = digitRecognizer.probabilities(bitmap);
            bitmap.recycle();
            if (probs[i] == null) {
                for (Mat d : digits) d.release();
                return null;
            }
        }

        // Score every number that can appear on the board and keep the most likely one, rather
        // than each digit's own top guess: one digit can be 1 to 9 (never 0), two digits 10 to n
        int bestValue = -1;
        double bestScore = -1;
        if (probs.length == 1) {
            for (int v = 1; v <= Math.min(9, n); v++) {
                if (probs[0][v] > bestScore) {
                    bestScore = probs[0][v];
                    bestValue = v;
                }
            }
        } else if (probs.length == 2) {
            for (int v = 10; v <= n; v++) {
                double score = probs[0][v / 10] * probs[1][v % 10];
                if (score > bestScore) {
                    bestScore = score;
                    bestValue = v;
                }
            }
        }
        if (bestValue < 0) {
            for (Mat d : digits) d.release();
            return null;
        }

        // Per-digit strength (geometric mean), so one- and two-digit readings can be compared
        double strength = Math.pow(bestScore, 1.0 / probs.length);
        return new Reading(bestValue, strength, digits);
    }

    private Mat binarize(Mat cell) {
        Mat blurred = new Mat();
        Imgproc.GaussianBlur(cell, blurred, new Size(3, 3), 0);

        Mat thresh = new Mat();
        Imgproc.adaptiveThreshold(
                blurred,
                thresh,
                255,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV,
                49,
                3
        );
        blurred.release();

        // Blank a frame on each edge to hide grid lines, then remove specks
        clearBorderBand(thresh, BORDER_BAND);
        Mat openKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(3, 3));
        Imgproc.morphologyEx(thresh, thresh, Imgproc.MORPH_OPEN, openKernel);
        openKernel.release();
        return thresh;
    }

    // The one or two blobs that make up the number in this cell, left to right; empty if none
    private List<Rect> findDigitBlobs(Mat thresh, Mat cell, int index) {
        List<MatOfPoint> contours = new ArrayList<>();
        Mat hierarchy = new Mat();
        Imgproc.findContours(thresh, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE);
        hierarchy.release();

        List<Rect> candidates = new ArrayList<>();
        Rect largestRect = null;
        double largestArea = 0;
        double cellArea = cell.rows() * cell.cols();

        for (MatOfPoint contour : contours) {
            Rect rect = Imgproc.boundingRect(contour);
            double area = Imgproc.contourArea(contour);
            contour.release();

            if (rect.height <= 0) continue;

            if (area > largestArea) {
                largestArea = area;
                largestRect = rect;
            }

            double aspectRatio = (double) rect.width / rect.height;

            double minArea = cellArea * 0.005;
            double maxAllowedArea = cellArea * 0.70;

            int minWidth = Math.max(2, (int) (cell.cols() * 0.04));
            int minHeight = Math.max(4, (int) (cell.rows() * MIN_DIGIT_HEIGHT_RATIO));

            // A blob that starts at the blanked frame and spans most of that edge is a grid line
            int innerW = cell.cols() - 2 * BORDER_BAND;
            int innerH = cell.rows() - 2 * BORDER_BAND;
            boolean touchesLeftOrRight = rect.x <= BORDER_BAND + 1 ||
                    rect.x + rect.width >= cell.cols() - BORDER_BAND - 1;
            boolean touchesTopOrBottom = rect.y <= BORDER_BAND + 1 ||
                    rect.y + rect.height >= cell.rows() - BORDER_BAND - 1;
            boolean isGridLine =
                    (touchesLeftOrRight && rect.height >= innerH * GRID_LINE_SPAN_RATIO) ||
                            (touchesTopOrBottom && rect.width >= innerW * GRID_LINE_SPAN_RATIO);

            // Upper aspect limit is wider than for 9x9, since two touching digits form one blob
            boolean validCandidate =
                    !isGridLine &&
                    area > minArea &&
                            area < maxAllowedArea &&
                            rect.width >= minWidth &&
                            rect.height >= minHeight &&
                            aspectRatio > 0.10 &&
                            aspectRatio < 2.5;

            if (validCandidate) candidates.add(rect);
        }

        if (candidates.isEmpty()) {
            if (largestRect == null) {
                Log.w(TAG, "no blob for cell: " + index + " (no contours)");
            } else {
                Log.w(TAG, "no blob for cell: " + index +
                        " largest rejected blob=" + largestRect.width + "x" + largestRect.height +
                        " cell=" + cell.cols() + "x" + cell.rows() +
                        " heightRatio=" + String.format(Locale.US, "%.2f", (double) largestRect.height / cell.rows()) +
                        " areaRatio=" + String.format(Locale.US, "%.3f", largestArea / cellArea) +
                        " aspect=" + String.format(Locale.US, "%.2f", (double) largestRect.width / largestRect.height) +
                        " at=" + largestRect.x + "," + largestRect.y);
            }
            return candidates;
        }

        List<Rect> pieces = mergeOverlapping(candidates);

        // The tallest blob is a digit; a second one is the other digit only if it is about as tall
        // and on the same line, so leftover specks and marks are ignored
        Collections.sort(pieces, (a, b) -> Integer.compare(b.height, a.height));
        Rect main = pieces.get(0);
        Rect partner = null;
        for (int i = 1; i < pieces.size(); i++) {
            Rect p = pieces.get(i);
            int overlap = Math.min(main.y + main.height, p.y + p.height) - Math.max(main.y, p.y);
            if (p.height >= main.height * PARTNER_HEIGHT_RATIO
                    && overlap >= Math.min(main.height, p.height) * PARTNER_VERTICAL_OVERLAP) {
                partner = p;
                break;
            }
        }

        if (partner == null) return Collections.singletonList(main);
        return main.x < partner.x ? Arrays.asList(main, partner) : Arrays.asList(partner, main);
    }

    // Joins pieces that overlap horizontally (one digit drawn in two strokes, such as some "5"s)
    private static List<Rect> mergeOverlapping(List<Rect> rects) {
        List<Rect> sorted = new ArrayList<>(rects);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.x, b.x));
        List<Rect> merged = new ArrayList<>();
        for (Rect r : sorted) {
            if (!merged.isEmpty()) {
                Rect last = merged.get(merged.size() - 1);
                int overlap = Math.min(last.x + last.width, r.x + r.width) - Math.max(last.x, r.x);
                if (overlap > MERGE_OVERLAP * Math.min(last.width, r.width)) {
                    int x1 = Math.min(last.x, r.x), y1 = Math.min(last.y, r.y);
                    int x2 = Math.max(last.x + last.width, r.x + r.width);
                    int y2 = Math.max(last.y + last.height, r.y + r.height);
                    merged.set(merged.size() - 1, new Rect(x1, y1, x2 - x1, y2 - y1));
                    continue;
                }
            }
            merged.add(r);
        }
        return merged;
    }

    // For a wide blob, the two halves cut at the thinnest column in its middle part; null if the
    // blob is not wide enough to be two digits
    private static List<Rect> splitWideBlob(Mat thresh, Rect blob) {
        if ((double) blob.width / blob.height <= WIDE_RATIO) return null;

        Mat region = thresh.submat(blob);
        Mat columns = new Mat();
        Core.reduce(region, columns, 0, Core.REDUCE_SUM, CvType.CV_32S);
        int lo = (int) (blob.width * 0.3), hi = (int) (blob.width * 0.7);
        int cut = lo;
        double thinnest = Double.MAX_VALUE;
        for (int x = lo; x < hi; x++) {
            double ink = columns.get(0, x)[0];
            if (ink < thinnest) {
                thinnest = ink;
                cut = x;
            }
        }
        columns.release();

        Rect left = tighten(region, new Rect(0, 0, cut, blob.height));
        Rect right = tighten(region, new Rect(cut, 0, blob.width - cut, blob.height));
        region.release();
        if (left == null || right == null) return null;
        return Arrays.asList(
                new Rect(blob.x + left.x, blob.y + left.y, left.width, left.height),
                new Rect(blob.x + right.x, blob.y + right.y, right.width, right.height));
    }

    // Bounding box of the ink inside area (in region's coordinates), or null if it has none
    private static Rect tighten(Mat region, Rect area) {
        Mat part = region.submat(area);
        Mat points = new Mat();
        Core.findNonZero(part, points);
        part.release();
        if (points.empty()) {
            points.release();
            return null;
        }
        Rect box = Imgproc.boundingRect(points);
        points.release();
        return new Rect(area.x + box.x, area.y + box.y, box.width, box.height);
    }

    // Grey-level gap between the blobs and the paper around them. Faint texture passes the
    // threshold too; real ink is much darker than the paper around it.
    private double inkContrast(Mat cell, Mat thresh, List<Rect> blobs) {
        Mat inkMask = Mat.zeros(thresh.size(), CvType.CV_8UC1);
        for (Rect r : blobs) thresh.submat(r).copyTo(inkMask.submat(r));
        Mat paperMask = new Mat();
        Core.bitwise_not(thresh, paperMask);
        clearBorderBand(paperMask, BORDER_BAND);

        double inkLevel = Core.mean(cell, inkMask).val[0];
        double paperLevel = Core.mean(cell, paperMask).val[0];
        inkMask.release();
        paperMask.release();
        return paperLevel - inkLevel;
    }

    // MNIST layout: the digit scaled so its longer side is 20 px, centered on a black 28x28 canvas
    private static Mat toMnist(Mat thresh, Rect rect) {
        Mat digit = thresh.submat(rect);
        Mat mnistCanvas = Mat.zeros(28, 28, CvType.CV_8UC1);

        double scale = 20.0 / Math.max(rect.width, rect.height);
        int scaledW = Math.max(1, (int) Math.round(rect.width * scale));
        int scaledH = Math.max(1, (int) Math.round(rect.height * scale));

        Mat scaledDigit = new Mat();
        Imgproc.resize(digit, scaledDigit, new Size(scaledW, scaledH), 0, 0, Imgproc.INTER_AREA);

        int xOffset = (28 - scaledW) / 2;
        int yOffset = (28 - scaledH) / 2;
        scaledDigit.copyTo(mnistCanvas.submat(new Rect(xOffset, yOffset, scaledW, scaledH)));

        digit.release();
        scaledDigit.release();
        return mnistCanvas;
    }

    // The model inputs side by side (28x28 for one digit, 56x28 for two), shown on long-press
    private static Bitmap debugImage(List<Mat> digits) {
        Mat row = new Mat();
        Core.hconcat(digits, row);
        Bitmap bitmap = Bitmap.createBitmap(row.cols(), row.rows(), Bitmap.Config.ARGB_8888);
        Utils.matToBitmap(row, bitmap);
        row.release();
        return bitmap;
    }

    private static void clearBorderBand(Mat binary, int borderSize) {
        int w = binary.cols();
        int h = binary.rows();

        // Top
        Imgproc.rectangle(binary, new Point(0, 0), new Point(w - 1, borderSize - 1), new Scalar(0), -1);
        // Bottom
        Imgproc.rectangle(binary, new Point(0, h - borderSize), new Point(w - 1, h - 1), new Scalar(0), -1);
        // Left
        Imgproc.rectangle(binary, new Point(0, 0), new Point(borderSize - 1, h - 1), new Scalar(0), -1);
        // Right
        Imgproc.rectangle(binary, new Point(w - borderSize, 0), new Point(w - 1, h - 1), new Scalar(0), -1);
    }
}
