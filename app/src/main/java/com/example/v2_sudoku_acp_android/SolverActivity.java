package com.example.v2_sudoku_acp_android;

import android.app.AlertDialog;
import android.content.ContentValues;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import org.opencv.core.Mat;
import org.opencv.imgcodecs.Imgcodecs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SolverActivity extends AppCompatActivity {
    private static final String TAG = "SolverActivity";
    private GridLayout sudokuGrid;
    private EditText[] cellArray;
    private Bitmap[] debugCellImages;
    private int n;
    private String imagePath;
    private DigitRecognizer digitRecognizer;
    private SudokuOcr sudokuOcr;
    private boolean solved = false;
    private Button btnSolve;
    private final ExecutorService solverExecutor = Executors.newSingleThreadExecutor();

    static {
        System.loadLibrary("native-lib");
    }

    public native String solveSudokuNative(String puzzleStr, int algorithm, int threads);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_solver);

        n = getIntent().getIntExtra("grid_size", 9);
        imagePath = getIntent().getStringExtra("image_path");
        if (n <= 0) n = 9;

        digitRecognizer = new DigitRecognizer(this);
        sudokuOcr = new SudokuOcr(digitRecognizer);

        sudokuGrid = findViewById(R.id.sudokuGrid);
        sudokuGrid.setRowCount(n);
        sudokuGrid.setColumnCount(n);

        cellArray = new EditText[n * n];
        debugCellImages = new Bitmap[n * n];
        createBoard();

        btnSolve = findViewById(R.id.btnSolve);
        btnSolve.setOnClickListener(v -> solveWithMCAS());
        btnSolve.setOnLongClickListener(v -> {
            exportOcrFixture();
            return true;
        });

        if (imagePath != null) {
            processFullBoard();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        solverExecutor.shutdown();
        if (digitRecognizer != null) {
            digitRecognizer.close();
        }
    }

    private void processFullBoard() {
        Mat fullImage = Imgcodecs.imread(imagePath, Imgcodecs.IMREAD_GRAYSCALE);
        if (fullImage.empty()) {
            Toast.makeText(this, "Error loading image", Toast.LENGTH_SHORT).show();
            return;
        }

        SudokuOcr.Result result = sudokuOcr.readBoard(fullImage, n);
        fullImage.release();

        for (int index = 0; index < n * n; index++) {
            debugCellImages[index] = result.cellImages[index];
            int value = result.values[index];

            if (value == SudokuOcr.EMPTY) {
                cellArray[index].setText("");
            } else if (value == SudokuOcr.UNREADABLE) {
                cellArray[index].setText("NA");
                cellArray[index].setTextColor(Color.RED);
            } else {
                cellArray[index].setText(String.valueOf(value));
                cellArray[index].setTextColor(Color.BLUE);
            }
        }

        markConflicts();
        Toast.makeText(this, "Scan Complete", Toast.LENGTH_SHORT).show();
    }

    // Value of a cell as shown on screen: 0 if empty, -1 if it is not a number from 1 to n
    private int cellValue(int index) {
        String text = cellArray[index].getText().toString().trim();
        if (text.isEmpty()) return 0;
        try {
            int value = Integer.parseInt(text);
            return (value >= 1 && value <= n) ? value : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // Flags values that repeat in a row, column or box, since one of them must be wrong
    private boolean markConflicts() {
        int blockSize = (int) Math.sqrt(n);
        if (blockSize == 0) return false;

        boolean found = false;
        for (int i = 0; i < n * n; i++) {
            int val = cellValue(i);
            if (val <= 0) continue;
            int r1 = i / n, c1 = i % n;

            for (int j = i + 1; j < n * n; j++) {
                if (val != cellValue(j)) continue;
                int r2 = j / n, c2 = j % n;

                boolean sameBox = (r1 / blockSize == r2 / blockSize) && (c1 / blockSize == c2 / blockSize);
                if (r1 == r2 || c1 == c2 || sameBox) {
                    cellArray[i].setTextColor(Color.RED);
                    cellArray[j].setTextColor(Color.RED);
                    found = true;
                }
            }
        }
        return found;
    }

    private void createBoard() {
        int blockSize = (int) Math.sqrt(n);
        if (blockSize == 0) blockSize = 3;
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int cellSize = (screenWidth - 64) / n;

        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                int index = r * n + c;
                EditText cell = new EditText(this);
                cell.setId(View.generateViewId());
                cellArray[index] = cell;

                GridLayout.LayoutParams params = new GridLayout.LayoutParams(GridLayout.spec(r), GridLayout.spec(c));
                params.width = cellSize;
                params.height = cellSize;
                params.setMargins(1, 1, 1, 1);
                cell.setLayoutParams(params);

                cell.setGravity(Gravity.CENTER);
                if (n == 9) {
                    cell.setTextSize(18);
                } else {
                    // Small cells (about 63 px for 16x16 on a 1080 px screen): the EditText's default
                    // padding would leave no room and hide the text, so drop it and size the text to
                    // fit two digits in the cell
                    cell.setPadding(0, 0, 0, 0);
                    cell.setIncludeFontPadding(false);
                    cell.setTextSize(TypedValue.COMPLEX_UNIT_PX, cellSize * 0.45f);
                }
                cell.setTextColor(Color.BLACK);
                cell.setInputType(InputType.TYPE_CLASS_NUMBER);
                cell.setBackground(null);
                cell.setTag(index);

                cell.setOnLongClickListener(v -> {
                    int pos = (int) v.getTag();
                    if (debugCellImages != null && debugCellImages[pos] != null) {
                        showDebugCell(debugCellImages[pos], pos);
                        return true;
                    } else {
                        Toast.makeText(this, "No image captured for cell " + pos, Toast.LENGTH_SHORT).show();
                        return true;
                    }
                });

                if (n == 9) {
                    cell.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1)});
                }

                if (((r / blockSize) + (c / blockSize)) % 2 == 0) {
                    cell.setBackgroundColor(Color.parseColor("#E0E0E0"));
                } else {
                    cell.setBackgroundColor(Color.parseColor("#FFFFFF"));
                }
                sudokuGrid.addView(cell);
            }
        }
    }

    private void solveWithMCAS() {
        String puzzle = buildPuzzleString();
        if (puzzle == null) return;

        setSolving(true);
        solverExecutor.execute(() -> {
            // algorithm 2 = MCAS, using 4 threads
            String solution = solveSudokuNative(puzzle, 2, 4);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                setSolving(false);
                showSolution(puzzle, solution);
            });
        });
    }

    private void setSolving(boolean solving) {
        btnSolve.setEnabled(!solving);
        btnSolve.setText(solving ? "Solving..." : "Solve with MCAS");
        for (EditText cell : cellArray) {
            cell.setEnabled(!solving);
        }
    }

    // Fills in the solution: the puzzle's clues in blue, the cells the solver filled in black
    private void showSolution(String puzzle, String solution) {
        if (solution != null && solution.length() == n * n) {
            for (int i = 0; i < solution.length(); i++) {
                char c = solution.charAt(i);
                if (c != '.') {
                    cellArray[i].setText(String.valueOf(fromSolverChar(c)));
                    boolean isClue = puzzle.charAt(i) != '.';
                    cellArray[i].setTextColor(isClue ? Color.BLUE : Color.BLACK);
                }
            }
            solved = true;
            Toast.makeText(this, "Solved!", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "No solution found within timeout", Toast.LENGTH_SHORT).show();
        }
    }

    // Checks the board and encodes it for the native solver. Returns null, after marking the
    // offending cells red and telling the user, if the board cannot be solved as entered.
    private String buildPuzzleString() {
        if (n != 9 && n != 16 && n != 25) {
            Toast.makeText(this, "Unsupported grid size: " + n, Toast.LENGTH_SHORT).show();
            return null;
        }

        // Drop marks from earlier checks so only current problems are red
        for (EditText cell : cellArray) {
            if (cell.getCurrentTextColor() == Color.RED) cell.setTextColor(Color.BLACK);
        }

        StringBuilder sb = new StringBuilder();
        int invalid = 0;
        for (int i = 0; i < cellArray.length; i++) {
            int value = cellValue(i);
            if (value < 0) {
                cellArray[i].setTextColor(Color.RED);
                invalid++;
            } else {
                sb.append(value == 0 ? '.' : toSolverChar(value));
            }
        }

        if (invalid > 0) {
            Toast.makeText(this, invalid + " cell(s) are not a number from 1 to " + n, Toast.LENGTH_LONG).show();
            return null;
        }
        if (markConflicts()) {
            Toast.makeText(this, "A value repeats in a row, column or box", Toast.LENGTH_LONG).show();
            return null;
        }
        return sb.toString();
    }

    // The C++ Board alphabet for values 1..n: 9x9 uses '1'-'9', 16x16 '0'-'9' then 'a'-'f',
    // 25x25 'a'-'y'
    private char toSolverChar(int value) {
        if (n == 9) return (char) ('0' + value);
        if (n == 16) return value <= 10 ? (char) ('0' + value - 1) : (char) ('a' + value - 11);
        return (char) ('a' + value - 1);
    }

    private int fromSolverChar(char c) {
        if (n == 9) return c - '0';
        if (n == 16) return (c >= '0' && c <= '9') ? c - '0' + 1 : c - 'a' + 11;
        return c - 'a' + 1;
    }

    // Saves the scanned image plus the board as currently shown (after manual corrections) as a
    // ground-truth pair for OcrAccuracyTest. Copy the pair into app/src/androidTest/assets/ocr_fixtures/.
    private void exportOcrFixture() {
        if (imagePath == null) {
            Toast.makeText(this, "No scanned image to export", Toast.LENGTH_SHORT).show();
            return;
        }
        if (solved) {
            Toast.makeText(this, "Export before solving: the board must show only the clues", Toast.LENGTH_LONG).show();
            return;
        }

        StringBuilder grid = new StringBuilder();
        for (int i = 0; i < cellArray.length; i++) {
            int value = cellValue(i);
            if (value < 0) {
                Toast.makeText(this, "Correct the unreadable cells first", Toast.LENGTH_SHORT).show();
                return;
            }
            grid.append(value == 0 ? "." : String.valueOf(value));
            grid.append((i + 1) % n == 0 ? "\n" : " ");
        }

        File dir = getExternalFilesDir("ocr_fixtures");
        String name = "board_" + n + "x" + n + "_" + System.currentTimeMillis();
        try (InputStream in = new FileInputStream(imagePath);
             OutputStream imageOut = new FileOutputStream(new File(dir, name + imageExtension()));
             OutputStream gridOut = new FileOutputStream(new File(dir, name + ".txt"))) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                imageOut.write(buffer, 0, read);
            }
            gridOut.write(grid.toString().getBytes(StandardCharsets.UTF_8));
            Toast.makeText(this, "Fixture saved: " + name, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Log.e(TAG, "Fixture export failed", e);
            Toast.makeText(this, "Export failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    // Extension of the scanned image (".png", or ".jpg" for older scans), kept on export so the
    // copied bytes match their file name
    private String imageExtension() {
        int dot = imagePath.lastIndexOf('.');
        return dot >= 0 ? imagePath.substring(dot) : ".png";
    }

    private void showDebugCell(Bitmap bitmap, int index) {
        ImageView imageView = new ImageView(this);
        imageView.setImageBitmap(bitmap);
        imageView.setAdjustViewBounds(true);
        imageView.setPadding(32, 32, 32, 32);

        int r = index / n;
        int c = index % n;

        new AlertDialog.Builder(this)
                .setTitle("Cell Debug [" + r + "," + c + "]")
                .setView(imageView)
                .setPositiveButton("Save to Gallery", (dialog, which) -> saveBitmapToGallery(bitmap, "cell_" + r + "_" + c))
                .setNegativeButton("Close", null)
                .show();
    }

    private void saveBitmapToGallery(Bitmap bitmap, String name) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name + ".jpg");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SudokuDebug");

        Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri != null) {
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out != null) {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out);
                    Toast.makeText(this, "Saved to Gallery", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Failed to open output stream", Toast.LENGTH_SHORT).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "Failed to save: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        }
    }
}
