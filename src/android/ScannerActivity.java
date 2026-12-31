package com.marcotribuzio.junction.scanner;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.text.TextDirectionHeuristics;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.content.res.ResourcesCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen scanner: CameraX live preview + ML Kit barcode analyzer, with
 * {@link ScannerFinderView}, a title on top and torch / NFC buttons at the bottom.
 *
 * Returns the first detected barcode via setResult(RESULT_OK, { text, format }).
 * Close button / back press → RESULT_CANCELED. NFC button → RESULT_OK with { action: "nfc" } and no text.
 */
public class ScannerActivity extends ComponentActivity {

    public static final String EXTRA_FORMATS   = "formats";
    public static final String EXTRA_TORCH     = "torch";
    public static final String EXTRA_FRONT     = "front";
    public static final String EXTRA_PROMPT    = "prompt";
    public static final String EXTRA_SCAN_LINE = "showScanLine";
    public static final String EXTRA_NFC_LABEL   = "nfcLabel";
    public static final String EXTRA_CLOSE_LABEL = "closeLabel";
    public static final String EXTRA_TORCH_LABEL = "torchLabel";
    public static final String RESULT_TEXT     = "text";
    public static final String RESULT_FORMAT   = "format";
    public static final String RESULT_ACTION   = "action";

    private static final int NAVY = Color.parseColor("#0B1422");
    /** The frozen picture stays this long, so that the reading is seen. */
    private static final long HOLD_AFTER_READING_MS = 420;

    private ExecutorService analysisExecutor;
    private BarcodeScanner barcodeScanner;
    private ProcessCameraProvider cameraProvider;
    private androidx.camera.core.Camera camera;
    private volatile boolean delivered = false;
    private boolean front     = false;
    private boolean torchOn   = false;
    private Typeface typeface;
    private PreviewView previewView;
    private ImageView still;
    private ScannerFinderView finder;
    private TextView title;
    private Button closeBtn;
    private Button torchBtn;
    private LinearLayout controls;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Predictive back (default with targetSdk 36): Activity.onBackPressed() is no longer
        // invoked, so register on the dispatcher to keep RESULT_CANCELED semantics.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                cancelAndFinish();
            }
        });

        String formatsCsv       = getIntent().getStringExtra(EXTRA_FORMATS);
        torchOn                 = getIntent().getBooleanExtra(EXTRA_TORCH, false);
        front                   = getIntent().getBooleanExtra(EXTRA_FRONT, false);
        final boolean scanLine  = getIntent().getBooleanExtra(EXTRA_SCAN_LINE, true);
        String prompt           = text(EXTRA_PROMPT);
        String nfcLabel         = text(EXTRA_NFC_LABEL);

        analysisExecutor = Executors.newSingleThreadExecutor();
        barcodeScanner   = BarcodeScanning.getClient(buildOptions(formatsCsv));

        showSystemBars();
        typeface = loadTypeface();

        final FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(NAVY);
        root.setClipChildren(false); // the shadow of the corners falls outside their view
        // The app has its own language: the side comes from the text, not from the phone.
        boolean rtl = TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(prompt, 0, prompt.length());
        root.setLayoutDirection(rtl ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);

        previewView = new PreviewView(this);
        // Drawn inside this window: the default mode has its own surface, which was at times copied
        // half empty when the picture stops, and showed through while the screen fades out.
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        root.addView(previewView, fill());

        still = new ImageView(this);
        still.setScaleType(ImageView.ScaleType.FIT_XY);
        root.addView(still, fill());

        // Darker top and bottom edges keep the title and the buttons readable over a bright picture.
        View topShade = shade(GradientDrawable.Orientation.TOP_BOTTOM);
        root.addView(topShade, edge(210, Gravity.TOP));
        root.addView(shade(GradientDrawable.Orientation.BOTTOM_TOP), edge(190, Gravity.BOTTOM));

        finder = new ScannerFinderView(this);
        finder.setHasLine(scanLine);
        int side = dp(ScannerFinderView.SIDE_DP);
        root.addView(finder, new FrameLayout.LayoutParams(side, side, Gravity.TOP | Gravity.LEFT));

        title = new TextView(this);
        title.setText(prompt);
        title.setTextColor(Color.WHITE);
        title.setShadowLayer(dp(5), 0, 0, ScannerFinderView.SHADOW);
        title.setTypeface(typeface);
        title.setIncludeFontPadding(false);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, scaledText(30, 42));
        title.setMaxLines(3);
        title.setMaxWidth(dp(560));
        title.setEllipsize(TextUtils.TruncateAt.END);
        ViewCompat.setAccessibilityHeading(title, true);
        FrameLayout.LayoutParams titleAt = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        titleAt.setMarginStart(dp(20));
        titleAt.setMarginEnd(dp(78)); // close button and a gap
        root.addView(title, titleAt);

        closeBtn = button(ScannerIcon.Kind.CLOSE, text(EXTRA_CLOSE_LABEL), false);
        closeBtn.setOnClickListener(v -> cancelAndFinish());
        FrameLayout.LayoutParams closeAt = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        closeAt.setMarginEnd(dp(14));
        root.addView(closeBtn, closeAt);

        controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        torchBtn = button(ScannerIcon.Kind.TORCH, text(EXTRA_TORCH_LABEL), false);
        torchBtn.setOnClickListener(v -> toggleTorch());
        torchBtn.setVisibility(View.GONE); // until the camera says it has one
        controls.addView(torchBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        if (!nfcLabel.isEmpty()) {
            Button nfcBtn = button(ScannerIcon.Kind.NFC, nfcLabel, true);
            nfcBtn.setOnClickListener(v -> finishForNfc());
            LinearLayout.LayoutParams nfcAt = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
            nfcAt.setMargins(dp(6), 0, dp(6), 0);
            controls.addView(nfcBtn, nfcAt);
        }
        root.addView(controls, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, all) -> {
            Insets safe = all.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            margin(title, safe.top + dp(14), 0);
            margin(closeBtn, safe.top + dp(6), 0);
            margin(controls, 0, safe.bottom + dp(22));
            return all;
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (delivered) return;
            finder.setX((r - l - side) / 2f);
            finder.setY((b - t) * 0.46f - side / 2f);
        });

        // The shade reaches below the title, however long it is.
        title.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int height = Math.max(dp(210), b + dp(90));
            if (topShade.getLayoutParams().height == height) return;
            topShade.getLayoutParams().height = height;
            topShade.post(topShade::requestLayout);
        });

        setContentView(root);
        startCamera(previewView, front);
    }

    /** The activity theme is full screen: bring the clock back, white, over the picture. */
    private void showSystemBars() {
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS); // the old theme leaves black bars
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setAppearanceLightStatusBars(false);
        bars.setAppearanceLightNavigationBars(false);
    }

    /** Hanken Grotesk ExtraBold, shipped with the plugin. Letters it lacks come from the system font. */
    private Typeface loadTypeface() {
        int id = getResources().getIdentifier("hanken_grotesk_extrabold", "font", getPackageName());
        Typeface found = null;
        try {
            if (id != 0) found = ResourcesCompat.getFont(this, id);
        } catch (RuntimeException ignored) { /* system font below */ }
        return found != null ? found : Typeface.create("sans-serif-black", Typeface.NORMAL);
    }

    private String text(String extra) {
        String value = getIntent().getStringExtra(extra);
        return value == null ? "" : value;
    }

    /** Follows the text size of the phone, up to a limit. */
    private float scaledText(int sp, int maxDp) {
        return Math.min(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, getResources().getDisplayMetrics()), dp(maxDp));
    }

    private FrameLayout.LayoutParams fill() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private FrameLayout.LayoutParams edge(int height, int gravity) {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(height), gravity);
    }

    private View shade(GradientDrawable.Orientation from) {
        View v = new View(this);
        v.setBackground(new GradientDrawable(from, new int[] { Color.parseColor("#B80B1422"), Color.parseColor("#000B1422") }));
        return v;
    }

    private void margin(View v, int top, int bottom) {
        ViewGroup.MarginLayoutParams at = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
        at.topMargin = top;
        at.bottomMargin = bottom;
        v.setLayoutParams(at);
    }

    /** Solid dark pill, 48 dp high. */
    private Button button(ScannerIcon.Kind kind, String label, boolean showsLabel) {
        Button btn = new Button(this, null, 0);
        btn.setGravity(Gravity.CENTER);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setFocusable(true);
        btn.setClickable(true);
        btn.setContentDescription(label);
        ScannerIcon icon = new ScannerIcon(kind, getResources().getDisplayMetrics().density);
        btn.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null);
        if (showsLabel) {
            btn.setText(label);
            btn.setAllCaps(false);
            btn.setSingleLine(true);
            btn.setTypeface(typeface);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, scaledText(16, 24));
            btn.setCompoundDrawablePadding(dp(8));
            btn.setPaddingRelative(dp(18), 0, dp(18), 0);
        } else {
            btn.setPaddingRelative(dp(12), 0, dp(12), 0);
        }
        paint(btn, false);
        return btn;
    }

    /** Lit (torch on): white with a dark icon. */
    private void paint(Button btn, boolean lit) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(lit ? Color.WHITE : NAVY);
        bg.setCornerRadius(dp(24));
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.parseColor("#40808A9A")), bg, null));
        btn.setTextColor(lit ? NAVY : Color.WHITE);
        ((ScannerIcon) btn.getCompoundDrawablesRelative()[0]).setColor(lit ? NAVY : Color.WHITE);
        btn.setSelected(lit);
    }

    private BarcodeScannerOptions buildOptions(String csv) {
        if (csv != null && !csv.isEmpty()) {
            String[] tokens = csv.split(",");
            int acc = 0;
            for (String t : tokens) acc |= formatToken(t.trim());
            if (acc != 0) {
                return new BarcodeScannerOptions.Builder().setBarcodeFormats(acc).build();
            }
        }
        return new BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build();
    }

    private int formatToken(String t) {
        switch (t.toUpperCase()) {
            case "QR_CODE":     return Barcode.FORMAT_QR_CODE;
            case "DATA_MATRIX": return Barcode.FORMAT_DATA_MATRIX;
            case "EAN_13":      return Barcode.FORMAT_EAN_13;
            case "EAN_8":       return Barcode.FORMAT_EAN_8;
            case "CODE_128":    return Barcode.FORMAT_CODE_128;
            case "CODE_39":     return Barcode.FORMAT_CODE_39;
            case "CODE_93":     return Barcode.FORMAT_CODE_93;
            case "ITF":         return Barcode.FORMAT_ITF;
            case "UPC_A":       return Barcode.FORMAT_UPC_A;
            case "UPC_E":       return Barcode.FORMAT_UPC_E;
            case "PDF_417":     return Barcode.FORMAT_PDF417;
            case "AZTEC":       return Barcode.FORMAT_AZTEC;
            case "CODABAR":     return Barcode.FORMAT_CODABAR;
            default:            return 0;
        }
    }

    private void startCamera(final PreviewView previewView, final boolean front) {
        final ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                cameraProvider = provider;

                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());

                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                analysis.setAnalyzer(analysisExecutor, this::analyze);

                CameraSelector selector = front
                        ? CameraSelector.DEFAULT_FRONT_CAMERA
                        : CameraSelector.DEFAULT_BACK_CAMERA;

                provider.unbindAll();
                camera = provider.bindToLifecycle(this, selector, preview, analysis);

                boolean hasTorch = camera.getCameraInfo().hasFlashUnit();
                torchBtn.setVisibility(hasTorch ? View.VISIBLE : View.GONE);
                torchOn = torchOn && hasTorch;
                if (torchOn) camera.getCameraControl().enableTorch(true);
                paint(torchBtn, torchOn);
            } catch (Exception e) {
                cancelAndFinish();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    @OptIn(markerClass = ExperimentalGetImage.class)
    @SuppressLint("UnsafeOptInUsageError")
    private void analyze(@NonNull ImageProxy imageProxy) {
        if (delivered || imageProxy.getImage() == null) {
            imageProxy.close();
            return;
        }
        InputImage image = InputImage.fromMediaImage(
                imageProxy.getImage(), imageProxy.getImageInfo().getRotationDegrees());
        // Size of the picture once upright: ML Kit gives the code's box in it.
        boolean turned = imageProxy.getImageInfo().getRotationDegrees() % 180 != 0;
        int width = turned ? imageProxy.getHeight() : imageProxy.getWidth();
        int height = turned ? imageProxy.getWidth() : imageProxy.getHeight();
        barcodeScanner.process(image)
                .addOnSuccessListener(found -> onBarcodes(found, width, height))
                .addOnCompleteListener(t -> imageProxy.close());
    }

    private void onBarcodes(List<Barcode> barcodes, int width, int height) {
        if (delivered || barcodes == null || barcodes.isEmpty()) return;
        for (Barcode b : barcodes) {
            String value = b.getRawValue();
            if (value != null && !value.isEmpty()) {
                deliver(value, formatName(b.getFormat()), onScreen(b.getBoundingBox(), width, height));
                return;
            }
        }
    }

    private String formatName(int format) {
        switch (format) {
            case Barcode.FORMAT_QR_CODE:     return "QR_CODE";
            case Barcode.FORMAT_DATA_MATRIX: return "DATA_MATRIX";
            case Barcode.FORMAT_EAN_13:      return "EAN_13";
            case Barcode.FORMAT_EAN_8:       return "EAN_8";
            case Barcode.FORMAT_CODE_128:    return "CODE_128";
            case Barcode.FORMAT_CODE_39:     return "CODE_39";
            case Barcode.FORMAT_CODE_93:     return "CODE_93";
            case Barcode.FORMAT_ITF:         return "ITF";
            case Barcode.FORMAT_UPC_A:       return "UPC_A";
            case Barcode.FORMAT_UPC_E:       return "UPC_E";
            case Barcode.FORMAT_PDF417:      return "PDF_417";
            case Barcode.FORMAT_AZTEC:       return "AZTEC";
            case Barcode.FORMAT_CODABAR:     return "CODABAR";
            default:                         return "UNKNOWN";
        }
    }

    /** The preview fills the screen and is centred: same scale and shift for the code's box. */
    private RectF onScreen(Rect box, int width, int height) {
        if (box == null) return null;
        float viewWidth = previewView.getWidth(), viewHeight = previewView.getHeight();
        float scale = Math.max(viewWidth / width, viewHeight / height);
        float x = (viewWidth - width * scale) / 2, y = (viewHeight - height * scale) / 2;
        RectF out = new RectF(box.left * scale + x, box.top * scale + y, box.right * scale + x, box.bottom * scale + y);
        if (front) out.set(viewWidth - out.right, out.top, viewWidth - out.left, out.bottom);
        return out;
    }

    private void deliver(final String text, final String format, final RectF code) {
        if (delivered) return;
        delivered = true;
        runOnUiThread(() -> {
            Intent data = new Intent();
            data.putExtra(RESULT_TEXT, text);
            data.putExtra(RESULT_FORMAT, format);
            setResult(RESULT_OK, data);
            showReading(code);
            still.postDelayed(this::finishWithFade, HOLD_AFTER_READING_MS);
        });
    }

    /** Read: one tap of the phone, the picture stops, the corners close on the code, everything else leaves. */
    private void showReading(RectF code) {
        Bitmap picture = previewView.getBitmap();
        if (picture != null) still.setImageBitmap(picture);
        if (cameraProvider != null) cameraProvider.unbindAll();
        finder.performHapticFeedback(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? HapticFeedbackConstants.CONFIRM : HapticFeedbackConstants.VIRTUAL_KEY);
        RectF target = code;
        if (target == null) {
            target = new RectF(finder.getX(), finder.getY(), finder.getX() + finder.getWidth(), finder.getY() + finder.getHeight());
            target.inset(dp(52), dp(52));
        }
        finder.closeOn(target);
        for (View v : new View[] { title, closeBtn, controls }) v.animate().alpha(0).setDuration(150).start();
    }

    private void toggleTorch() {
        if (delivered || camera == null || !camera.getCameraInfo().hasFlashUnit()) return;
        torchOn = !torchOn;
        camera.getCameraControl().enableTorch(torchOn);
        paint(torchBtn, torchOn);
    }

    /** The caller starts the NFC reading once this screen is gone. */
    private void finishForNfc() {
        if (delivered) return;
        delivered = true;
        setResult(RESULT_OK, new Intent().putExtra(RESULT_ACTION, "nfc"));
        finishWithFade();
    }

    private void cancelAndFinish() {
        if (delivered) return; // the reading is already on its way back
        delivered = true;
        setResult(RESULT_CANCELED);
        finishWithFade();
    }

    private void finishWithFade() {
        finish();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (analysisExecutor != null) analysisExecutor.shutdown();
        if (barcodeScanner != null) barcodeScanner.close();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
