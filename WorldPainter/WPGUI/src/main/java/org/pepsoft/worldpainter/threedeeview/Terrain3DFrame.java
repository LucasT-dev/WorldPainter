
package org.pepsoft.worldpainter.threedeeview;

import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Bounds;
import javafx.geometry.Point3D;
import javafx.scene.*;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.Pane;
import javafx.scene.paint.Color;
import javafx.scene.paint.PhongMaterial;
import javafx.scene.shape.*;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.scene.transform.Rotate;
import javafx.scene.transform.Translate;
import org.pepsoft.util.IconUtils;
import org.pepsoft.worldpainter.ColourScheme;
import org.pepsoft.worldpainter.Dimension;
import org.pepsoft.worldpainter.Overlay;
import org.pepsoft.worldpainter.Tile;
import org.pepsoft.worldpainter.TileRenderer;
import org.pepsoft.worldpainter.biomeschemes.CustomBiomeManager;
import org.pepsoft.worldpainter.layers.Layer;
import org.pepsoft.worldpainter.layers.FloodWithLava;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.pepsoft.worldpainter.Constants.TILE_SIZE;

/**
 * Real-time 3D view of the complete WorldPainter dimension.
 * Uses three levels of detail:
 *   1 = full resolution
 *   2 = half resolution
 *   4 = quarter resolution
 * JavaFX scene modifications are performed on the JavaFX Application Thread.
 */
public class Terrain3DFrame extends JFrame
        implements Dimension.Listener, Tile.Listener {

    public static final Image ICON = IconUtils.loadScaledImage(
            "org/pepsoft/worldpainter/icons/shovel-icon.png");

    private static final Icon ICON_PIN =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/pin.png");
    private static final Icon ICON_UPDATE =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/update.png");
    private static final Icon ICON_SMOOTH_BLOCK =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/block_smooth.png");
    private static final Icon ICON_WATER_LAVA =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/water_lava.png");
    private static final Icon ICON_TOPOLOGY =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/contours.png");
    private static final Icon ICON_SCREENSHOT =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/screenshot.png");
    private static final Icon ICON_SUN =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/sun.png");
    private static final Icon ICON_COMPASS =
            IconUtils.loadScaledIcon("org/pepsoft/worldpainter/icons/compass.png");

    // ---------------------------------------------------------------------
    // LOD configuration
    // ---------------------------------------------------------------------

    private static final int LOD_NEAR = 1;
    private static final int LOD_MIDDLE = 2;
    private static final int LOD_FAR = 4;

    private static final int UPDATE_TERRAIN = 1;
    private static final int UPDATE_FLUIDS = 2;
    private static final int UPDATE_ALL = UPDATE_TERRAIN | UPDATE_FLUIDS;

    private static final PhongMaterial WATER_MATERIAL =
            new PhongMaterial(Color.rgb(40, 100, 200, 0.6));

    private static final PhongMaterial LAVA_MATERIAL =
            new PhongMaterial(Color.rgb(230, 90, 0, 0.95));

    private static final Color SKY_COLOR = Color.SKYBLUE;

    // Distances are measured in world blocks from the camera's pan pivot.
    private static final double LOD_NEAR_DISTANCE = 400.0;
    private static final double LOD_MIDDLE_DISTANCE = 1000.0;

    //
    private static final float SMOOTH_ERROR_NEAR = 0.20f;
    private static final float SMOOTH_ERROR_MIDDLE = 0.40f;
    private static final float SMOOTH_ERROR_FAR = 0.75f;

    private static final int SMOOTH_MAX_PATCH_SIZE = 8;

    // Delay after camera movement before rebuilding tiles at their new LOD.
    private static final int LOD_REFRESH_DELAY_MS = 700;

    private volatile int updateDelayMs = 250;


    private final Dimension dimension;
    private final ColourScheme colourScheme;
    private final CustomBiomeManager customBiomeManager;
    private final Point focus;
    private final float baseHeight;

    private final Group world = new Group();
    private final Group terrainRoot = new Group();
    private final Group fluidRoot = new Group();
    private final Group lightsRoot = new Group();

    private final Map<Long, Group> terrainGroups = new HashMap<>();
    private final Map<Long, Group> fluidGroups = new HashMap<>();

    private final Map<Long, Integer> loadedLodSteps = new ConcurrentHashMap<>();

    private final Map<Long, MeshView> terrainViews = new HashMap<>();
    private final Map<Long, MeshView> waterViews = new HashMap<>();
    private final Map<Long, MeshView> lavaViews = new HashMap<>();
    private final Map<Long, PhongMaterial> terrainMaterials = new HashMap<>();

    private long lastCullingUpdate = 0;

    private final ScheduledExecutorService updateExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "WorldPainter 3D updater");
                thread.setDaemon(true);
                return thread;
            });

    private final Object dirtyLock = new Object();
    private final Map<Long, Integer> dirtyTiles = new HashMap<>();

    private ScheduledFuture<?> pendingUpdate;
    private ScheduledFuture<?> pendingLodUpdate;

    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile boolean blockMode = true;
    private volatile boolean showContourLines = false;
    private volatile boolean lightingEnabled = true;

    // Scene
    private Scene scene;

    private final Group compassGroup = new Group();

    private boolean lightsAdded;
    private PointLight sunLight;

    private PerspectiveCamera camera;
    private Rotate cameraTurn;
    private Rotate cameraTilt;
    // Camera values are copied here so the worker can calculate LOD safely.

    //


    private volatile double cameraPivotX;
    private volatile double cameraPivotZ;
    private volatile double cameraDistance = 500.0;

    // HUD values.
    private Text hudText;
    private long lastHudUpdate;
    private long frameCount;
    private long lastFpsTime;
    private double currentFps;

    public Terrain3DFrame(Dimension dimension,
                          ColourScheme colourScheme,
                          CustomBiomeManager customBiomeManager,
                          Point focus) {
        super("3D view");

        setIconImage(ICON);

        this.dimension = dimension;
        this.colourScheme = colourScheme;
        this.customBiomeManager = customBiomeManager;
        this.focus = new Point(focus);
        this.baseHeight = Math.max(dimension.getHeightAt(focus.x, focus.y), 0);

        Platform.setImplicitExit(false);

        setLayout(new BorderLayout());

        add(createToolbar(), BorderLayout.NORTH);

        final JFXPanel panel = new JFXPanel();
        add(panel, BorderLayout.CENTER);


        setSize(1000, 700);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);

        world.getChildren().addAll(terrainRoot, fluidRoot, lightsRoot);

        dimension.addDimensionListener(this);
        for (Tile tile : dimension.getTiles()) {
            tile.addListener(this);
        }

        Platform.runLater(() -> {
            if (!closed.get()) {
                createScene();
                panel.setScene(scene);
            }
        });

        reloadAll();
    }

    // ---------------------------------------------------------------------
    // Toolbar
    // ---------------------------------------------------------------------

    private JToolBar createToolbar() {
        final JToolBar toolbar = new JToolBar();
        toolbar.setFloatable(false);
        toolbar.setRollover(true);
        toolbar.setBorder(BorderFactory.createEmptyBorder(3, 5, 3, 5));

        toolbar.add(new JLabel("update delay:"));

        final JSpinner delaySpinner = new JSpinner(
                new SpinnerNumberModel(updateDelayMs, 25, 5000, 25));
        delaySpinner.setToolTipText(
                "Wait time after a change before recalculation (milliseconds)");
        delaySpinner.setPreferredSize(new java.awt.Dimension(82, 26));
        delaySpinner.addChangeListener(event ->
                updateDelayMs = ((Number) delaySpinner.getValue()).intValue());

        toolbar.add(delaySpinner);
        toolbar.add(new JLabel(" ms"));
        toolbar.addSeparator(new java.awt.Dimension(12, 1));

        final JToggleButton modeButton = new JToggleButton("", blockMode);
        modeButton.setIcon(ICON_SMOOTH_BLOCK);
        modeButton.setSelected(blockMode);
        modeButton.setToolTipText(
                "Toggle between smoothed relief and blocky rendering");
        modeButton.addActionListener(event -> {
            blockMode = modeButton.isSelected();
            reloadAll();
        });

        toolbar.add(modeButton);
        toolbar.addSeparator(new java.awt.Dimension(8, 1));

        final JToggleButton contoursButton = new JToggleButton("", false);
        contoursButton.setIcon(ICON_TOPOLOGY);
        contoursButton.setSelected(showContourLines);
        contoursButton.setToolTipText("Show / Hide contours");
        contoursButton.addActionListener(event -> {
            showContourLines = contoursButton.isSelected();
            reloadAll();
        });
        toolbar.add(contoursButton);

        final JToggleButton compassButton = new JToggleButton("", false);
        compassButton.setIcon(ICON_COMPASS);
        compassButton.setSelected(true);
        compassButton.setToolTipText("Show / Hide compass");
        compassButton.addActionListener(event -> Platform.runLater(() ->
                setCompassVisible(compassButton.isSelected())
        ));
        toolbar.add(compassButton);

        toolbar.addSeparator(new java.awt.Dimension(8, 1));

        final JToggleButton fluidsButton = new JToggleButton("", true);
        fluidsButton.setIcon(ICON_WATER_LAVA);
        fluidsButton.setToolTipText("Show / Hide water ad lava");
        fluidsButton.addActionListener(event ->
                Platform.runLater(() ->
                        fluidRoot.setVisible(fluidsButton.isSelected())));
        toolbar.add(fluidsButton);

        final JToggleButton lightingButton = new JToggleButton("", true);
        lightingButton.setIcon(ICON_SUN);
        lightingButton.setToolTipText("Enable / Disable sun light");
        lightingButton.addActionListener(event -> {
            lightingEnabled = lightingButton.isSelected();
            Platform.runLater(() -> {
                if (sunLight != null) {
                    sunLight.setLightOn(lightingEnabled);
                }
            });
        });
        toolbar.add(lightingButton);

        toolbar.add(createSceneColorSelector());

        final JButton captureButton = new JButton();
        captureButton.setIcon(ICON_SCREENSHOT);
        captureButton.setToolTipText("Save an image of the 3D view");
        captureButton.addActionListener(event -> captureScene());

        toolbar.add(captureButton);

        toolbar.addSeparator(new java.awt.Dimension(8, 1));

        final JToggleButton pinButton = new JToggleButton("", false);
        pinButton.setIcon(ICON_PIN);
        pinButton.setToolTipText("Pin the window");
        pinButton.addActionListener(event ->
                setAlwaysOnTop(pinButton.isSelected()));
        toolbar.add(pinButton);
        toolbar.addSeparator(new java.awt.Dimension(8, 1));

        final JButton refreshButton = new JButton("");
        refreshButton.setIcon(ICON_UPDATE);
        refreshButton.setToolTipText("Update all tiles");
        refreshButton.addActionListener(event -> reloadAll());
        toolbar.add(refreshButton);


        return toolbar;
    }

    private void createCompass() {

        final Circle background = new Circle(45);
        background.setFill(Color.rgb(20, 20, 20, 0.75));
        background.setStroke(Color.LIGHTGRAY);
        background.setStrokeWidth(1.5);

        // Aiguille Nord
        final Line north = new Line(0, 0, 0, -25);
        north.setStroke(Color.RED);
        north.setStrokeWidth(4);

        // Aiguille Sud
        final Line south = new Line(0, 0, 0, 25);
        south.setStroke(Color.WHITE);
        south.setStrokeWidth(4);

        // Directions cardinales
        final Text n = createCompassLabel("N", Color.RED, -5, -24);
        final Text s = createCompassLabel("S", Color.WHITE, -5, 39);
        final Text e = createCompassLabel("E", Color.WHITE, 32, 5);
        final Text w = createCompassLabel("O", Color.WHITE, -40, 5);

        compassGroup.getChildren().addAll(
                background,
                north,
                south,
                n, s, e, w
        );
    }

    private void updateCompass() {
        if (compassGroup == null || cameraTurn == null) {
            return;
        }

        compassGroup.setRotate(-cameraTurn.getAngle());
    }

    private Text createCompassLabel(
            String value,
            Color color,
            double x,
            double y) {

        final Text text = new Text(value);
        text.setFill(color);
        text.setFont(Font.font("Arial", FontWeight.BOLD, 12));
        text.setTranslateX(x);
        text.setTranslateY(y);

        return text;
    }

    private void setCompassVisible(boolean visible) {

        if (compassGroup != null) {
            compassGroup.setVisible(visible);
            compassGroup.setManaged(false);
        }
    }

    private JComboBox<String> createSceneColorSelector() {
        final JComboBox<String> selector = new JComboBox<>();

        for (Field field : Color.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers())
                    && field.getType() == Color.class) {
                selector.addItem(field.getName());
            }
        }

        selector.setSelectedItem("SKYBLUE");

        selector.addActionListener(event -> {
            final String colorName = (String) selector.getSelectedItem();

            if (colorName == null) {
                return;
            }

            try {
                final Color color = (Color) Color.class
                        .getField(colorName)
                        .get(null);

                Platform.runLater(() -> scene.setFill(color));

            } catch (ReflectiveOperationException e) {
                e.printStackTrace();
            }
        });


        return selector;
    }

    private void captureScene() {
        if (scene == null) {
            return;
        }

        final FileDialog dialog = new FileDialog(this, "Enregistrer la capture", FileDialog.SAVE);
        dialog.setFile("terrain-3d.png");
        dialog.setFilenameFilter((dir, name) -> name.toLowerCase().endsWith(".png"));
        dialog.setVisible(true);

        final String filename = dialog.getFile();
        if (filename == null) {
            return;
        }

        File file = new File(dialog.getDirectory(), filename);
        if (!file.getName().toLowerCase().endsWith(".png")) {
            file = new File(file.getParentFile(), file.getName() + ".png");
        }

        final File outputFile = file;

        Platform.runLater(() -> {
            try {
                final int width = (int) scene.getWidth();
                final int height = (int) scene.getHeight();

                final WritableImage image = new WritableImage(width, height);
                scene.snapshot(image);

                final BufferedImage bufferedImage = SwingFXUtils.fromFXImage(image, null);
                ImageIO.write(bufferedImage, "png", outputFile);

            } catch (Exception e) {
                e.printStackTrace();

                SwingUtilities.invokeLater(() ->
                        JOptionPane.showMessageDialog(
                                this,
                                "Impossible d'enregistrer la capture : " + e.getMessage(),
                                "Erreur de capture",
                                JOptionPane.ERROR_MESSAGE
                        )
                );
            }
        });
    }

    // ---------------------------------------------------------------------
    // Tile loading and update scheduling
    // ---------------------------------------------------------------------

    private void reloadAll() {
        synchronized (dirtyLock) {
            dirtyTiles.clear();

            for (Tile tile : dimension.getTiles()) {
                dirtyTiles.put(tileKey(tile.getX(), tile.getY()), UPDATE_ALL);
            }
            schedulePendingUpdateLocked(0);
        }
    }

    /**
     * Reloads only tiles whose LOD has changed.
     */
    private void reloadChangedLods() {
        synchronized (dirtyLock) {

            if (closed.get()) {
                return;
            }

            // Check currently existing tiles.
            for (Tile tile : dimension.getTiles()) {
                final int tx = tile.getX();
                final int ty = tile.getY();
                final long key = tileKey(tx, ty);

                final int newLod = calculateLodStep(tx, ty);
                final Integer oldLod = loadedLodSteps.get(key);

                if (oldLod == null || oldLod != newLod) {
                    dirtyTiles.merge(key, UPDATE_ALL,
                            (oldFlags, newFlags) -> oldFlags | newFlags);
                }
            }

            // Also detect tiles that have disappeared.
            for (long key : loadedLodSteps.keySet()) {
                final int tx = (int) (key >> 32);
                final int ty = (int) key;

                if (dimension.getTile(tx, ty) == null) {
                    dirtyTiles.put(key, UPDATE_ALL);
                }
            }

            if (!dirtyTiles.isEmpty()) {
                schedulePendingUpdateLocked(0);
            }
        }
    }

    private void markTileDirty(int tx, int ty, int updateFlags) {
        final long key = tileKey(tx, ty);

        synchronized (dirtyLock) {
            dirtyTiles.merge(key, updateFlags, (oldFlags, newFlags) ->
                    oldFlags | newFlags);

            if (pendingUpdate == null && !closed.get()) {
                schedulePendingUpdateLocked(updateDelayMs);
            }
        }
    }

    private void schedulePendingUpdateLocked(long delayMs) {
        if (pendingUpdate != null) {
            pendingUpdate.cancel(false);
        }

        pendingUpdate = updateExecutor.schedule(
                this::processDirtyTiles, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Rebuilds tiles one at a time. Waiting for the JavaFX update to finish
     * prevents a large queue of TileData objects and meshes from accumulating.
     */
    private void processDirtyTiles() {
        final Map<Long, Integer> changed;

        synchronized (dirtyLock) {
            changed = new HashMap<>(dirtyTiles);
            dirtyTiles.clear();
            pendingUpdate = null;
        }

        if (closed.get() || changed.isEmpty()) {
            return;
        }

        final TileRenderer renderer =
                new TileRenderer(dimension, colourScheme,
                        customBiomeManager, 0, true, null);

        renderer.setContourLines(showContourLines);
        renderer.setContourSeparation(10);

        for (Map.Entry<Long, Integer> entry : changed.entrySet()) {
            if (closed.get()) {
                return;
            }

            final long key = entry.getKey();
            final int flags = entry.getValue();

            final int tx = (int) (key >> 32);
            final int ty = (int) key;

            final Tile tile = dimension.getTile(tx, ty);

            if (tile == null) {
                runFxAndWait(() -> removeTileNode(key));
                continue;
            }

            final int lodStep = calculateLodStep(tx, ty);

            final Integer oldLod = loadedLodSteps.get(key);

            // A LOD change always requires a complete rebuild.
            final int effectiveFlags =
                    oldLod == null || oldLod != lodStep
                            ? UPDATE_ALL : flags;

            final TileData data = loadTile(
                    tile, renderer, lodStep, effectiveFlags);

            if (data != null) {
                runFxAndWait(() -> updateTileNode(data, effectiveFlags));
            }
        }

        synchronized (dirtyLock) {
            if (!dirtyTiles.isEmpty()
                    && pendingUpdate == null
                    && !closed.get()) {
                schedulePendingUpdateLocked(updateDelayMs);
            }
        }
    }

    private void runFxAndWait(Runnable action) {
        if (closed.get()) {
            return;
        }

        final CountDownLatch latch = new CountDownLatch(1);

        Platform.runLater(() -> {
            try {
                if (!closed.get()) {
                    action.run();
                }
            } finally {
                latch.countDown();
            }
        });

        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------------------------------------------------------------------
    // LOD calculation
    // ---------------------------------------------------------------------

    private int calculateLodStep(int tileX, int tileY) {
        final double tileWorldX =
                tileX * (double) TILE_SIZE + TILE_SIZE / 2.0 - focus.x;
        final double tileWorldZ =
                focus.y - tileY * (double) TILE_SIZE - TILE_SIZE / 2.0;

        final double dx = tileWorldX - cameraPivotX;
        final double dz = tileWorldZ - cameraPivotZ;
        final double distance = Math.sqrt(dx * dx + dz * dz);

        // When zoomed out, reduce detail more aggressively.
        final double zoomFactor = Math.max(
                0.35, Math.min(2.0, 500.0 / Math.abs(cameraDistance)));

        final double nearLimit = LOD_NEAR_DISTANCE * zoomFactor;
        final double middleLimit = LOD_MIDDLE_DISTANCE * zoomFactor;

        if (distance <= nearLimit) {
            return LOD_NEAR;
        } else if (distance <= middleLimit) {
            return LOD_MIDDLE;
        } else {
            return LOD_FAR;
        }
    }

    private void scheduleLodRefresh() {
        if (closed.get()) {
            return;
        }

        synchronized (dirtyLock) {
            if (pendingLodUpdate != null) {
                pendingLodUpdate.cancel(false);
            }

            pendingLodUpdate = updateExecutor.schedule(() -> {
                if (!closed.get()) {
                    reloadChangedLods();
                }
            }, LOD_REFRESH_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    // ---------------------------------------------------------------------
    // Tile data
    // ---------------------------------------------------------------------

    private TileData loadTile(
            Tile tile,
            TileRenderer renderer,
            int lodStep,
            int updateFlags) {

        final int tx = tile.getX();
        final int ty = tile.getY();

        final TileData result = new TileData();

        result.tileX = tx;
        result.tileY = ty;
        result.lodStep = lodStep;

        result.x = tx * TILE_SIZE - focus.x;
        result.z = focus.y - ty * TILE_SIZE;
        result.base = baseHeight;

        if ((updateFlags & UPDATE_TERRAIN) != 0) {

            final BufferedImage renderedImage = new BufferedImage(
                    TILE_SIZE, TILE_SIZE, BufferedImage.TYPE_INT_RGB);

            renderer.renderTile(tile, renderedImage, 0, 0);

            result.image = reduceTexture(renderedImage, lodStep);

            for (int y = 0; y <= TILE_SIZE; y++) {
                for (int x = 0; x <= TILE_SIZE; x++) {
                    float height = dimension.getHeightAt(
                            tx * TILE_SIZE + x,
                            ty * TILE_SIZE + y);

                    if (height == -Float.MAX_VALUE) {
                        height = tile.getHeight(
                                Math.min(x, TILE_SIZE - 1),
                                Math.min(y, TILE_SIZE - 1));
                    }
                    result.heights[y][x] = height;
                }
            }
        }

        if ((updateFlags & UPDATE_FLUIDS) != 0) {
            addGreedyFluids(tile, result, lodStep);
        }

        return result;
    }

    private BufferedImage reduceTexture(BufferedImage source, int step) {
        if (step <= 1) {
            return source;
        }

        final int size = Math.max(1, TILE_SIZE / step);
        final BufferedImage reduced = new BufferedImage(
                size, size, BufferedImage.TYPE_INT_RGB);

        final Graphics2D graphics = reduced.createGraphics();
        try {
            graphics.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, size, size, null);
        } finally {
            graphics.dispose();
        }

        return reduced;
    }

    // ---------------------------------------------------------------------
    // JavaFX tile nodes
    // ---------------------------------------------------------------------

    private void updateTileNode(TileData tile, int updateFlags) {
        final long key = tileKey(tile.tileX, tile.tileY);

        // Terrain
        if ((updateFlags & UPDATE_TERRAIN) != 0) {
            Group terrainGroup = terrainGroups.computeIfAbsent(key, k -> {
                Group group = new Group();
                terrainRoot.getChildren().add(group);
                return group;
            });

            PhongMaterial terrainMaterial = terrainMaterials.computeIfAbsent(
                    key, k -> new PhongMaterial()
            );

            terrainMaterial.setDiffuseMap(SwingFXUtils.toFXImage(tile.image, null));

            TriangleMesh terrainMesh = blockMode
                    ? blockMesh(tile)
                    : smoothMesh(tile);

            updateMeshView(
                    terrainGroup,
                    terrainViews,
                    key,
                    terrainMesh,
                    terrainMaterial
            );
        }

        // Fluides
        if ((updateFlags & UPDATE_FLUIDS) != 0) {
            Group fluidGroup = fluidGroups.computeIfAbsent(key, k -> {
                Group group = new Group();
                fluidRoot.getChildren().add(group);
                return group;
            });

            TriangleMesh waterMesh = tile.water.isEmpty()
                    ? null
                    : tile.water.toMesh();

            TriangleMesh lavaMesh = tile.lava.isEmpty()
                    ? null
                    : tile.lava.toMesh();

            updateMeshView(
                    fluidGroup,
                    waterViews,
                    key,
                    waterMesh,
                    WATER_MATERIAL
            );

            updateMeshView(
                    fluidGroup,
                    lavaViews,
                    key,
                    lavaMesh,
                    LAVA_MATERIAL
            );
        }

        loadedLodSteps.put(key, tile.lodStep);
    }

    private void removeTileNode(long key) {
        Group terrainGroup = terrainGroups.remove(key);
        if (terrainGroup != null) {
            terrainRoot.getChildren().remove(terrainGroup);
        }

        Group fluidGroup = fluidGroups.remove(key);
        if (fluidGroup != null) {
            fluidRoot.getChildren().remove(fluidGroup);
        }

        terrainViews.remove(key);
        waterViews.remove(key);
        lavaViews.remove(key);
        terrainMaterials.remove(key);

        loadedLodSteps.remove(key);
    }

    // ---------------------------------------------------------------------
    // Lighting, camera and scene
    // ---------------------------------------------------------------------

    private void addLights() {
        if (lightsAdded) {
            return;
        }

        sunLight = new PointLight(Color.gray(0.7));
        sunLight.setLightOn(lightingEnabled);
        sunLight.getTransforms().add(new Translate(-2000, -2000, -1000));

        final AmbientLight ambient = new AmbientLight(Color.gray(0.45));

        lightsRoot.getChildren().addAll(sunLight, ambient);
        lightsAdded = true;
    }

    private void createScene() {
        addLights();

        final Translate pivot = new Translate();
        final Rotate turn = new Rotate(0, Rotate.Y_AXIS);
        final Rotate tilt = new Rotate(-35, Rotate.X_AXIS);
        final Translate distance = new Translate(0, 0, -500);

        camera = new PerspectiveCamera(true);
        camera.setNearClip(1);
        camera.setFarClip(20000);
        camera.getTransforms().addAll(pivot, turn, tilt, distance);

        this.cameraTurn = turn;
        this.cameraTilt = tilt;

        final SubScene subScene = new SubScene(
                world, 1000, 700, true, SceneAntialiasing.BALANCED);

        subScene.setCamera(camera);

        final Pane root = new Pane();

        root.getChildren().add(subScene);

        subScene.widthProperty().bind(root.widthProperty());
        subScene.heightProperty().bind(root.heightProperty());

        // Compass
        createCompass();

        compassGroup.setManaged(false);
        compassGroup.setLayoutX(50);

        root.getChildren().add(compassGroup);

        // bottom left
        compassGroup.layoutYProperty().bind(
                root.heightProperty().subtract(50)
        );

        // Technical HUD.
        hudText = new Text(12, 20, "3D");
        hudText.setFont(Font.font("Monospaced", FontWeight.BOLD, 12));
        hudText.setFill(Color.BLACK);
        hudText.setMouseTransparent(true);

        final Text shadow = new Text(12, 20, "3D");
        shadow.setFont(Font.font("Monospaced", 12));
        shadow.setFill(Color.TRANSPARENT);
        shadow.setStroke(Color.TRANSPARENT);
        shadow.setStrokeWidth(0);
        shadow.setMouseTransparent(true);

        final Group hud = new Group(shadow, hudText);
        hud.setMouseTransparent(true);
        root.getChildren().add(hud);

        final AnimationTimer fpsTimer = new AnimationTimer() {
            @Override
            public void handle(long now) {
                frameCount++;

                if (lastFpsTime == 0) {
                    lastFpsTime = now;
                }

                if (now - lastCullingUpdate >= 100_000_000L) {
                    updateFrustumCulling();
                    lastCullingUpdate = now;
                }

                if (now - lastHudUpdate >= 500_000_000L) {


                    final double elapsed =
                            (now - lastFpsTime) / 1_000_000_000.0;

                    if (elapsed > 0) {
                        currentFps = frameCount / elapsed;
                    }

                    frameCount = 0;
                    lastFpsTime = now;
                    lastHudUpdate = now;

                    final Runtime runtime = Runtime.getRuntime();
                    final long used = runtime.totalMemory() - runtime.freeMemory();
                    final long max = runtime.maxMemory();

                    final double memoryPercent =
                            used * 100.0 / max;

                    final int loaded = terrainGroups.size();
                    final int queued;

                    synchronized (dirtyLock) {
                        queued = dirtyTiles.size();
                    }

                    long terrainTriangles = 0;
                    long fluidTriangles = 0;

                    for (Group group : terrainGroups.values()) {
                        terrainTriangles += countTriangles(group);
                    }

                    for (Group group : fluidGroups.values()) {
                        fluidTriangles += countTriangles(group);
                    }

                    long totalTriangles = terrainTriangles + fluidTriangles;

                    final String info = String.format(
                            java.util.Locale.ROOT,
                            """
                                    FPS: %.1f
                                    Java memory: %.0f / %.0f Mo (%.1f%%)
                                    Tiles loaded: %d
                                    Tiles pending: %d
                                    Terrain triangles: %,d
                                    Fluide triangles : %,d
                                    Total triangles: %,d
                                    """,
                            currentFps,
                            used / 1048576.0,
                            max / 1048576.0,
                            memoryPercent,
                            loaded,
                            queued,
                            terrainTriangles,
                            fluidTriangles,
                            totalTriangles
                    );

                    hudText.setText(info);
                    shadow.setText(info);
                }
            }
        };

        fpsTimer.start();

        // Left drag: orbit; other-button drag: pan; wheel: zoom.
        final double[] last = new double[2];

        sceneMouseHandlers(root, pivot, turn, tilt, distance, last);

        scene = new Scene(root);

        scene.setFill(SKY_COLOR);

        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.B) {
                blockMode = !blockMode;
                reloadAll();
            } else if (e.getCode() == KeyCode.F5) {
                reloadAll();
            }
        });

    }

    private void sceneMouseHandlers(Pane root,
                                    Translate pivot,
                                    Rotate turn,
                                    Rotate tilt,
                                    Translate distance,
                                    double[] last) {

        root.setOnMousePressed(e -> {
            last[0] = e.getSceneX();
            last[1] = e.getSceneY();
        });

        root.setOnMouseDragged(e -> {
            final double dx = e.getSceneX() - last[0];
            final double dy = e.getSceneY() - last[1];

            last[0] = e.getSceneX();
            last[1] = e.getSceneY();

            if (e.isPrimaryButtonDown()) {
                turn.setAngle(turn.getAngle() + dx * 0.4);
                tilt.setAngle(Math.max(
                        -89, Math.min(-5, tilt.getAngle() - dy * 0.4)));
            } else {
                final double angle = Math.toRadians(turn.getAngle());
                final double speed = -distance.getZ() / 700;

                pivot.setX(pivot.getX()
                        + (-dx * Math.cos(angle) + dy * Math.sin(angle)) * speed);

                pivot.setZ(pivot.getZ()
                        + (dx * Math.sin(angle) + dy * Math.cos(angle)) * speed);

                cameraChanged(pivot, distance);
            }
            updateCompass();

        });


        root.setOnMouseReleased(e -> cameraChanged(pivot, distance));

        root.setOnScroll(e -> {
            distance.setZ(Math.max(
                    -3000,
                    Math.min(-30, distance.getZ()
                            * (e.getDeltaY() > 0 ? 0.85 : 1.18))));

            cameraChanged(pivot, distance);
        });
    }

    private void cameraChanged(Translate pivot, Translate distance) {
        cameraPivotX = pivot.getX();
        cameraPivotZ = pivot.getZ();
        cameraDistance = distance.getZ();

        scheduleLodRefresh();
    }

    // ---------------------------------------------------------------------
    // Utilities
    // ---------------------------------------------------------------------

    private static long tileKey(int x, int y) {
        return (((long) x) << 32) | (y & 0xffffffffL);
    }

    // ---------------------------------------------------------------------
    // Dimension.Listener
    // ---------------------------------------------------------------------

    @Override
    public void tilesAdded(Dimension dimension, Set<Tile> tiles) {
        for (Tile tile : tiles) {
            tile.addListener(this);
            markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
        }
    }

    @Override
    public void tilesRemoved(Dimension dimension, Set<Tile> tiles) {
        for (Tile tile : tiles) {
            tile.removeListener(this);
            markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
        }
    }

    @Override
    public void overlayAdded(Dimension dimension, int index, Overlay overlay) {
        // Overlays are not currently rendered in this 3D view.
    }

    @Override
    public void overlayRemoved(Dimension dimension, int index, Overlay overlay) {
        // Overlays are not currently rendered in this 3D view.
    }

    // ---------------------------------------------------------------------
    // Tile.Listener
    // ---------------------------------------------------------------------

    @Override
    public void heightMapChanged(Tile tile) {
        markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
    }

    @Override
    public void terrainChanged(Tile tile) {
        markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
    }

    @Override
    public void waterLevelChanged(Tile tile) {
        markTileDirty(tile.getX(), tile.getY(), UPDATE_FLUIDS);
    }

    @Override
    public void seedsChanged(Tile tile) {
        markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
    }

    @Override
    public void layerDataChanged(Tile tile, Set<Layer> changedLayers) {
        if (changedLayers == null || changedLayers.isEmpty()) {
            markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
            return;
        }

        int flags = 0;

        for (Layer layer : changedLayers) {
            if (layer == FloodWithLava.INSTANCE) {
                flags |= UPDATE_FLUIDS;
            } else {
                flags |= UPDATE_TERRAIN;
            }
        }

        markTileDirty(tile.getX(), tile.getY(), flags);
    }

    @Override
    public void allBitLayerDataChanged(Tile tile) {
        markTileDirty(tile.getX(), tile.getY(), UPDATE_ALL);
    }

    @Override
    public void allNonBitlayerDataChanged(Tile tile) {
        markTileDirty(tile.getX(), tile.getY(), UPDATE_TERRAIN);
    }

    // ---------------------------------------------------------------------
    // Disposal
    // ---------------------------------------------------------------------

    @Override
    public void dispose() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        dimension.removeDimensionListener(this);

        for (Tile tile : dimension.getTiles()) {
            tile.removeListener(this);
        }

        synchronized (dirtyLock) {
            if (pendingUpdate != null) {
                pendingUpdate.cancel(false);
                pendingUpdate = null;
            }

            if (pendingLodUpdate != null) {
                pendingLodUpdate.cancel(false);
                pendingLodUpdate = null;
            }

            dirtyTiles.clear();
        }

        updateExecutor.shutdownNow();
        super.dispose();
    }

    // ---------------------------------------------------------------------
    // Mesh generation
    // ---------------------------------------------------------------------

    private boolean isInCameraFrustum(Node node) {
        if (camera == null || scene == null) {
            return true;
        }

        Bounds bounds = node.localToScene(node.getBoundsInLocal());

        // Center of the bounding box in scenic coordinates
        Point3D centerScene = new Point3D(
                (bounds.getMinX() + bounds.getMaxX()) / 2.0,
                (bounds.getMinY() + bounds.getMaxY()) / 2.0,
                (bounds.getMinZ() + bounds.getMaxZ()) / 2.0
        );

        // Conversion into the camera coordinate system
        Point3D center = camera.sceneToLocal(centerScene);

        // Radius encompassing the bounding box
        double radius = 0.5 * Math.sqrt(
                Math.pow(bounds.getWidth(), 2)
                        + Math.pow(bounds.getHeight(), 2)
                        + Math.pow(bounds.getDepth(), 2)
        );

        double z = center.getZ();


        // Behind the camera or too far away
        if (z + radius < camera.getNearClip()
                || z - radius > camera.getFarClip()) {
            return false;
        }

        // Distance in front of the camera used to calculate the frustum
        double distance = Math.max(z, camera.getNearClip());

        double fov = Math.toRadians(camera.getFieldOfView());
        double aspect = scene.getWidth() / scene.getHeight();

        double halfHeight;
        double halfWidth;

        if (camera.isVerticalFieldOfView()) {
            halfHeight = distance * Math.tan(fov / 2.0);
            halfWidth = halfHeight * aspect;
        } else {
            halfWidth = distance * Math.tan(fov / 2.0);
            halfHeight = halfWidth / aspect;
        }

        double horizontalAngle = Math.atan(halfWidth / distance);
        double verticalAngle = Math.atan(halfHeight / distance);

        double horizontalMargin = radius / Math.cos(horizontalAngle);
        double verticalMargin = radius / Math.cos(verticalAngle);

        return Math.abs(center.getX()) <= halfWidth + horizontalMargin
                && Math.abs(center.getY()) <= halfHeight + verticalMargin;
    }

    private void updateFrustumCulling() {
        for (Map.Entry<Long, Group> entry : terrainGroups.entrySet()) {
            long key = entry.getKey();

            Group terrainGroup = entry.getValue();
            Group fluidGroup = fluidGroups.get(key);

            boolean visible = isInCameraFrustum(terrainGroup);

            terrainGroup.setVisible(visible);

            if (fluidGroup != null) {
                fluidGroup.setVisible(visible);
            }
        }
    }



    private TriangleMesh smoothMesh(TileData tile) {
        final int step = tile.lodStep;
        final int cells = TILE_SIZE / step;
        final int size = cells + 1;

        final float error;

        if (step == LOD_NEAR) {
            error = SMOOTH_ERROR_NEAR;
        } else if (step == LOD_MIDDLE) {
            error = SMOOTH_ERROR_MIDDLE;
        } else {
            error = SMOOTH_ERROR_FAR;
        }

        // Vertices and UVs
        final float[] points = new float[size * size * 3];
        final float[] texCoords = new float[size * size * 2];

        int p = 0;
        int t = 0;

        for (int gy = 0; gy <= cells; gy++) {
            final int y = gy * step;
            final float z = tile.z - y;
            final float v = y / (float) TILE_SIZE;

            for (int gx = 0; gx <= cells; gx++) {
                final int x = gx * step;

                points[p++] = tile.x + x;
                points[p++] = tile.base - tile.heights[y][x];
                points[p++] = z;

                texCoords[t++] = x / (float) TILE_SIZE;
                texCoords[t++] = v;
            }
        }

        // Adaptive construction of triangles
        final SmoothFaceBuilder faces = new SmoothFaceBuilder();

        appendAdaptivePatch(
                tile,
                step,
                cells,
                0,
                0,
                cells,
                cells,
                error,
                faces
        );

        final TriangleMesh mesh = new TriangleMesh();

        mesh.getPoints().setAll(points);
        mesh.getTexCoords().setAll(texCoords);
        mesh.getFaces().setAll(faces.toArray());

        final int[] smoothingGroups = new int[faces.triangleCount()];
        java.util.Arrays.fill(smoothingGroups, 1);

        mesh.getFaceSmoothingGroups().setAll(smoothingGroups);

        return mesh;
    }



    private TriangleMesh blockMesh(TileData tile) {
        final Quads quads = new Quads();
        final int step = tile.lodStep;

        final int nx = (TILE_SIZE + step - 1) / step;
        final int ny = (TILE_SIZE + step - 1) / step;

        final float[][] heights = new float[ny][nx];
        final float[][] eastHeights = new float[ny][nx];
        final float[][] southHeights = new float[ny][nx];

        /*
         * Preparation of heights.
         *
         * Each cell retains exactly the height
         */
        for (int gy = 0; gy < ny; gy++) {
            for (int gx = 0; gx < nx; gx++) {
                final int x = gx * step;
                final int y = gy * step;

                final int xNext = Math.min(x + step, TILE_SIZE);
                final int yNext = Math.min(y + step, TILE_SIZE);

                final float h =
                        tile.base - Math.round(tile.heights[y][x]);

                final float east =
                        tile.base - Math.round(tile.heights[y][xNext]);

                final float south =
                        tile.base - Math.round(tile.heights[yNext][x]);

                heights[gy][gx] = h;
                eastHeights[gy][gx] = east;
                southHeights[gy][gx] = south;
            }
        }

        /*
         * Greedy meshing of horizontal surface
         */
        final boolean[][] used = new boolean[ny][nx];

        for (int gy = 0; gy < ny; gy++) {
            for (int gx = 0; gx < nx; gx++) {

                if (used[gy][gx]) {
                    continue;
                }

                final float h = heights[gy][gx];

                // Horizontal extension
                int width = 1;

                while (gx + width < nx
                        && !used[gy][gx + width]
                        && Float.compare(
                        heights[gy][gx + width], h) == 0) {
                    width++;
                }

                // Vertical extension
                int height = 1;

                boolean canExtend = true;

                while (gy + height < ny && canExtend) {

                    for (int dx = 0; dx < width; dx++) {
                        if (used[gy + height][gx + dx]
                                || Float.compare(
                                heights[gy + height][gx + dx],
                                h) != 0) {
                            canExtend = false;
                            break;
                        }
                    }

                    if (canExtend) {
                        height++;
                    }
                }

                // Mark merged cells
                for (int dy = 0; dy < height; dy++) {
                    for (int dx = 0; dx < width; dx++) {
                        used[gy + dy][gx + dx] = true;
                    }
                }

                final int x = gx * step;
                final int y = gy * step;

                final int xNext = Math.min(
                        (gx + width) * step, TILE_SIZE);

                final int yNext = Math.min(
                        (gy + height) * step, TILE_SIZE);

                final float u1 = x / (float) TILE_SIZE;
                final float v1 = y / (float) TILE_SIZE;
                final float u2 = xNext / (float) TILE_SIZE;
                final float v2 = yNext / (float) TILE_SIZE;

                final float x1 = tile.x + x;
                final float x2 = tile.x + xNext;

                final float z1 = tile.z - y;
                final float z2 = tile.z - yNext;

                quads.addSloped(
                        u1, v1, u2, v2,
                        x1, h, z1,
                        x1, h, z2,
                        x2, h, z2,
                        x2, h, z1
                );
            }
        }

        /*
         * Greedy meshing of east-facing faces
         *
         * Merging of vertical faces that share the same
         * starting and ending heights.
         */
        for (int gx = 0; gx < nx; gx++) {

            int gy = 0;

            while (gy < ny) {

                final float h = heights[gy][gx];
                final float east = eastHeights[gy][gx];

                if (Float.compare(h, east) == 0) {
                    gy++;
                    continue;
                }

                int endY = gy + 1;

                while (endY < ny
                        && Float.compare(
                        heights[endY][gx], h) == 0
                        && Float.compare(
                        eastHeights[endY][gx], east) == 0) {
                    endY++;
                }

                final int x = gx * step;
                final int y = gy * step;
                final int yNext = Math.min(endY * step, TILE_SIZE);

                final int xNext = Math.min(x + step, TILE_SIZE);

                final float u = xNext / (float) TILE_SIZE;
                final float v1 = y / (float) TILE_SIZE;
                final float v2 = yNext / (float) TILE_SIZE;

                final float x2 = tile.x + xNext;

                final float z1 = tile.z - y;
                final float z2 = tile.z - yNext;

                quads.addSloped(
                        u, v1, u, v2,
                        x2, h, z1,
                        x2, h, z2,
                        x2, east, z2,
                        x2, east, z1
                );

                gy = endY;
            }
        }

        /*
         * Greddy meshinf of south facing faces
         *
         * Same principle, but merging along the X-axis.
         */
        for (int gy = 0; gy < ny; gy++) {

            int gx = 0;

            while (gx < nx) {

                final float h = heights[gy][gx];
                final float south = southHeights[gy][gx];

                if (Float.compare(h, south) == 0) {
                    gx++;
                    continue;
                }

                int endX = gx + 1;

                while (endX < nx
                        && Float.compare(
                        heights[gy][endX], h) == 0
                        && Float.compare(
                        southHeights[gy][endX], south) == 0) {
                    endX++;
                }

                final int x = gx * step;
                final int xNext = Math.min(endX * step, TILE_SIZE);

                final int yNext = Math.min(
                        (gy + 1) * step, TILE_SIZE);

                final float u1 = x / (float) TILE_SIZE;
                final float u2 = xNext / (float) TILE_SIZE;
                final float v = yNext / (float) TILE_SIZE;

                final float x1 = tile.x + x;
                final float x2 = tile.x + xNext;

                final float z2 = tile.z - yNext;

                quads.addSloped(
                        u1, v, u2, v,
                        x1, h, z2,
                        x2, h, z2,
                        x2, south, z2,
                        x1, south, z2
                );

                gx = endX;
            }
        }

        return quads.toMesh();
    }

    private void addGreedyFluids(Tile tile, TileData result, int lodStep) {
        final int size = (TILE_SIZE + lodStep - 1) / lodStep;

        // 0 = no fluid, 1 = water, 2 = lava
        final byte[][] types = new byte[size][size];
        final int[][] levels = new int[size][size];

        // Collect cells containing water or lava.
        for (int gy = 0; gy < size; gy++) {
            for (int gx = 0; gx < size; gx++) {
                final int x = gx * lodStep;
                final int y = gy * lodStep;

                final int level = tile.getWaterLevel(x, y);

                if (level > tile.getIntHeight(x, y)) {
                    types[gy][gx] = tile.getBitLayerValue(
                            FloodWithLava.INSTANCE, x, y) ? (byte) 2 : (byte) 1;

                    levels[gy][gx] = level;
                }
            }
        }

        final boolean[][] used = new boolean[size][size];

        // Merging of rectangles of the same type and level.
        for (int gy = 0; gy < size; gy++) {
            for (int gx = 0; gx < size; gx++) {
                if (used[gy][gx] || types[gy][gx] == 0) {
                    continue;
                }

                final byte type = types[gy][gx];
                final int level = levels[gy][gx];

                // Extend horizontally.
                int width = 1;

                while (gx + width < size
                        && !used[gy][gx + width]
                        && types[gy][gx + width] == type
                        && levels[gy][gx + width] == level) {
                    width++;
                }

                // Expand vertically if the entire row matches.
                int height = 1;

                outer:
                while (gy + height < size) {
                    for (int dx = 0; dx < width; dx++) {
                        final int nx = gx + dx;
                        final int ny = gy + height;

                        if (used[ny][nx]
                                || types[ny][nx] != type
                                || levels[ny][nx] != level) {
                            break outer;
                        }
                    }

                    height++;
                }

                // Mark merged cells.
                for (int dy = 0; dy < height; dy++) {
                    for (int dx = 0; dx < width; dx++) {
                        used[gy + dy][gx + dx] = true;
                    }
                }

                // Dimensions of the merged rectangle.
                final int startX = gx * lodStep;
                final int startY = gy * lodStep;

                final int endX = Math.min(
                        (gx + width) * lodStep, TILE_SIZE);

                final int endY = Math.min(
                        (gy + height) * lodStep, TILE_SIZE);

                final float h = baseHeight - level - 0.5f;

                final float x1 = result.x + startX;
                final float z1 = result.z - startY;

                final float x2 = result.x + endX;
                final float z2 = result.z - endY;

                final Quads fluid = type == 2 ? result.lava : result.water;

                fluid.add(0.5f, 0.5f,
                        x1, h, z1,
                        x1, h, z2,
                        x2, h, z2,
                        x2, h, z1);
            }
        }
    }

    private void updateMeshView(
            Group group,
            Map<Long, MeshView> views,
            long key,
            TriangleMesh mesh,
            PhongMaterial material) {

        MeshView meshView = views.get(key);

        // More geometry: remove the old MeshView
        if (mesh == null || mesh.getFaces().size() == 0) {
            if (meshView != null) {
                group.getChildren().remove(meshView);
                views.remove(key);
            }
            return;
        }

        // Create the MeshView only if it does not exist
        if (meshView == null) {
            meshView = new MeshView();
            meshView.setCullFace(CullFace.NONE);

            views.put(key, meshView);
            group.getChildren().add(meshView);
        }

        // Update the mesh and its material
        meshView.setMesh(mesh);
        meshView.setMaterial(material);
    }


    private void appendAdaptivePatch(
            TileData tile,
            int step,
            int cells,
            int gx,
            int gy,
            int width,
            int height,
            float maxError,
            SmoothFaceBuilder faces) {

        // An elementary cell: original geometry.
        if (width == 1 && height == 1) {
            final int a = gy * (cells + 1) + gx;
            final int b = a + 1;
            final int c = a + cells + 1;
            final int d = c + 1;

            faces.addTriangle(a, c, b);
            faces.addTriangle(b, c, d);
            return;
        }

        final boolean touchesBorder =
                gx == 0
                        || gy == 0
                        || gx + width == cells
                        || gy + height == cells;

        final boolean tooLarge =
                width > SMOOTH_MAX_PATCH_SIZE
                        || height > SMOOTH_MAX_PATCH_SIZE;

        final boolean tooMuchError =
                !isPatchAcceptable(
                        tile, step,
                        gx, gy,
                        width, height,
                        maxError
                );

        // Area to be subdivided
        if (touchesBorder || tooLarge || tooMuchError
                || width == 1 || height == 1) {

            final int leftWidth = width > 1 ? width / 2 : width;
            final int rightWidth = width > 1 ? width - leftWidth : 0;

            final int topHeight = height > 1 ? height / 2 : height;
            final int bottomHeight = height > 1 ? height - topHeight : 0;

            appendAdaptivePatch(
                    tile, step, cells,
                    gx, gy,
                    leftWidth, topHeight,
                    maxError, faces
            );

            if (rightWidth > 0) {
                appendAdaptivePatch(
                        tile, step, cells,
                        gx + leftWidth, gy,
                        rightWidth, topHeight,
                        maxError, faces
                );
            }

            if (bottomHeight > 0) {
                appendAdaptivePatch(
                        tile, step, cells,
                        gx, gy + topHeight,
                        leftWidth, bottomHeight,
                        maxError, faces
                );
            }

            if (rightWidth > 0 && bottomHeight > 0) {
                appendAdaptivePatch(
                        tile, step, cells,
                        gx + leftWidth, gy + topHeight,
                        rightWidth, bottomHeight,
                        maxError, faces
                );
            }

            return;
        }

        // Sufficiently regular zone:
        // we construct a fan of triangles from its center.
        appendSimplifiedPatch(
                gx, gy,
                width, height,
                cells,
                faces
        );
    }


    private boolean isPatchAcceptable(
            TileData tile,
            int step,
            int gx,
            int gy,
            int width,
            int height,
            float maxError) {

        final int x0 = gx * step;
        final int y0 = gy * step;

        final int x1 = (gx + width) * step;
        final int y1 = (gy + height) * step;

        final float h00 = tile.heights[y0][x0];
        final float h10 = tile.heights[y0][x1];
        final float h01 = tile.heights[y1][x0];
        final float h11 = tile.heights[y1][x1];

        for (int dy = 1; dy < height; dy++) {
            final float ty = dy / (float) height;
            final int y = (gy + dy) * step;

            for (int dx = 1; dx < width; dx++) {
                final float tx = dx / (float) width;
                final int x = (gx + dx) * step;

                final float top =
                        h00 + (h10 - h00) * tx;

                final float bottom =
                        h01 + (h11 - h01) * tx;

                final float interpolated =
                        top + (bottom - top) * ty;

                final float actual = tile.heights[y][x];

                if (Math.abs(actual - interpolated) > maxError) {
                    return false;
                }
            }
        }

        return true;
    }


    private void appendSimplifiedPatch(
            int gx,
            int gy,
            int width,
            int height,
            int cells,
            SmoothFaceBuilder faces) {

        final int size = cells + 1;

        final int centerX = gx + width / 2;
        final int centerY = gy + height / 2;

        final int center = centerY * size + centerX;

        final int first = gy * size + gx;
        int previous = first;

        // Left edge: top to bottom
        for (int y = gy + 1; y <= gy + height; y++) {
            final int current = y * size + gx;

            faces.addTriangle(center, previous, current);
            previous = current;
        }

        // Bottom edge: left to right
        for (int x = gx + 1; x <= gx + width; x++) {
            final int current = (gy + height) * size + x;

            faces.addTriangle(center, previous, current);
            previous = current;
        }

        // Right edge: bottom to top
        for (int y = gy + height - 1; y >= gy; y--) {
            final int current = y * size + gx + width;

            faces.addTriangle(center, previous, current);
            previous = current;
        }

        // Top edge: right to left
        for (int x = gx + width - 1; x > gx; x--) {
            final int current = gy * size + x;

            faces.addTriangle(center, previous, current);
            previous = current;
        }

        // Closing
        faces.addTriangle(center, previous, first);
    }






    private long countTriangles(Group group) {
        long triangles = 0;

        for (Node node : group.getChildren()) {
            if (node instanceof MeshView) {
                Mesh mesh = ((MeshView) node).getMesh();

                if (mesh instanceof TriangleMesh triangleMesh) {
                    triangles += triangleMesh.getFaces().size() / 6;
                }
            }
        }

        return triangles;
    }

    private long countAllTriangles() {
        long triangles = 0;

        for (Group group : terrainGroups.values()) {
            triangles += countTriangles(group);
        }

        for (Group group : fluidGroups.values()) {
            triangles += countTriangles(group);
        }

        return triangles;
    }

    // ---------------------------------------------------------------------
    // Quad helper
    // ---------------------------------------------------------------------

    private static final class Quads {

        private float[] points = new float[4096];
        private float[] texCoords = new float[2048];

        private int quadCount;

        void add(float u, float v, float... corners) {
            addSloped(u, v, u, v, corners);
        }

        void addSloped(float u1, float v1,
                       float u2, float v2,
                       float... corners) {

            if (corners.length != 12) {
                throw new IllegalArgumentException(
                        "A quad must contain exactly 12 coordinates");
            }

            ensureCapacity(quadCount + 1);

            System.arraycopy(corners, 0,
                    points, quadCount * 12, 12);

            final int t = quadCount * 8;

            texCoords[t] = u1;
            texCoords[t + 1] = v1;
            texCoords[t + 2] = u1;
            texCoords[t + 3] = v2;
            texCoords[t + 4] = u2;
            texCoords[t + 5] = v2;
            texCoords[t + 6] = u2;
            texCoords[t + 7] = v1;

            quadCount++;
        }

        private void ensureCapacity(int required) {
            final int requiredPoints = required * 12;
            final int requiredTexCoords = required * 8;

            if (requiredPoints > points.length) {
                points = Arrays.copyOf(points,
                        Math.max(requiredPoints, points.length * 2));
            }

            if (requiredTexCoords > texCoords.length) {
                texCoords = Arrays.copyOf(texCoords,
                        Math.max(requiredTexCoords, texCoords.length * 2));
            }
        }

        TriangleMesh toMesh() {
            final int pointCount = quadCount * 12;
            final int texCount = quadCount * 8;

            final int[] indices = new int[quadCount * 12];

            for (int q = 0, i = 0; q < quadCount; q++) {
                final int p = q * 4;

                indices[i++] = p;
                indices[i++] = p;

                indices[i++] = p + 1;
                indices[i++] = p + 1;

                indices[i++] = p + 3;
                indices[i++] = p + 3;

                indices[i++] = p + 3;
                indices[i++] = p + 3;

                indices[i++] = p + 1;
                indices[i++] = p + 1;

                indices[i++] = p + 2;
                indices[i++] = p + 2;
            }

            final TriangleMesh mesh = new TriangleMesh();

            mesh.getPoints().setAll(
                    Arrays.copyOf(points, pointCount));

            mesh.getTexCoords().setAll(
                    Arrays.copyOf(texCoords, texCount));

            mesh.getFaces().setAll(indices);

            return mesh;
        }

        boolean isEmpty() {
            return quadCount == 0;
        }

        int size() {
            return quadCount;
        }
    }

    // ---------------------------------------------------------------------
    // SmoothFaceBuilder
    // ---------------------------------------------------------------------

    private static final class SmoothFaceBuilder {

        private int[] data = new int[4096];
        private int position = 0;

        void addTriangle(int a, int b, int c) {
            ensureCapacity(position + 6);

            data[position++] = a;
            data[position++] = a;

            data[position++] = b;
            data[position++] = b;

            data[position++] = c;
            data[position++] = c;
        }

        private void ensureCapacity(int required) {
            if (required > data.length) {
                int newSize = Math.max(
                        required,
                        data.length * 2
                );

                data = java.util.Arrays.copyOf(data, newSize);
            }
        }

        int[] toArray() {
            return java.util.Arrays.copyOf(data, position);
        }

        int triangleCount() {
            return position / 6;
        }
    }


    // ---------------------------------------------------------------------
    // Tile data
    // ---------------------------------------------------------------------

    private static final class TileData {
        private final float[][] heights = new float[TILE_SIZE + 1][TILE_SIZE + 1];

        private final Quads water = new Quads();
        private final Quads lava = new Quads();

        private int tileX;
        private int tileY;
        private int lodStep = LOD_NEAR;

        private BufferedImage image;

        private float x;
        private float z;
        private float base;
    }
}
