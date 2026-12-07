package app.freerouting.rules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.autoroute.maze.AutorouteEngine;
import app.freerouting.board.facade.BasicBoard;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.core.StoppableThread;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.kicad.KiCadDesignRules;
import app.freerouting.io.kicad.KiCadDesignRulesTranslator;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.io.specctra.DsnWriter;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Tests for per-net-class minimum trace width ({@code min_width} in DSN and KiCad DRU). */
class NetClassMinWidthTest {

  private static RoutingBoard loadBoard(String dsn) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(dsn.getBytes(StandardCharsets.UTF_8)),
            null,
            null,
            "min-width-test");
    assertInstanceOf(BoardReadResult.Success.class, result);
    return (RoutingBoard) ((BoardReadResult.Success) result).board();
  }

  private static Pin findPin(BasicBoard board, String componentName) {
    for (Item item : board.getItems()) {
      if (item instanceof Pin pin
          && componentName.equals(board.components.get(pin.getComponentId()).name)) {
        return pin;
      }
    }
    throw new AssertionError("Pin not found for component " + componentName);
  }

  @Test
  void dsnParsesClassAndLayerMinWidthAndRoundTrips() throws IOException {
    String dsn =
        """
        (pcb min_width_roundtrip
          (resolution um 1)
          (unit um)
          (structure
            (layer top (type signal))
            (layer bottom (type signal))
            (boundary (rect pcb 0 0 20000 10000))
            (via V)
            (rule (width 200) (min_width 120) (clearance 150)))
          (placement
            (component C
              (place A 4000 5000 front 0)
              (place B 8000 5000 front 0)
              (place D 12000 5000 front 0)
              (place E 16000 5000 front 0)
              (place F 12000 8000 front 0)
              (place G 16000 8000 front 0)))
          (library
            (image C (pin P 1 0 0))
            (padstack P (shape (circle top 300)))
            (padstack V (shape (circle top 500)) (shape (circle bottom 500)) (attach off)))
          (network
            (net PWR (pins A-1 B-1))
            (net ODD (pins F-1 G-1))
            (net SIG (pins D-1 E-1))
            (class power PWR
              (circuit (use_via V))
              (rule (width 250) (min_width 190) (clearance 150))
              (layer_rule bottom (rule (width 300) (min_width 220))))
            (class odd_min ODD
              (circuit (use_via V))
              (rule (width 250) (min_width 191) (clearance 150)))
            (class signal SIG
              (circuit (use_via V))
              (rule (width 200) (clearance 150)))))
        """;

    RoutingBoard board = loadBoard(dsn);
    int pwrNet = board.rules.nets.get("PWR", 1).netNumber;
    int oddNet = board.rules.nets.get("ODD", 1).netNumber;
    int sigNet = board.rules.nets.get("SIG", 1).netNumber;

    assertEquals(125, board.rules.getTraceHalfWidth(pwrNet, 0));
    assertEquals(95, board.rules.getMinAllowedTraceHalfWidth(pwrNet, 0));
    assertEquals(150, board.rules.getTraceHalfWidth(pwrNet, 1));
    assertEquals(110, board.rules.getMinAllowedTraceHalfWidth(pwrNet, 1));
    // Odd DSN minimum width rounds up so full width (2 * 96 = 192) never drops below 191.
    assertEquals(96, board.rules.getMinAllowedTraceHalfWidth(oddNet, 0));
    // Class without explicit min_width inherits the default rule's min_width.
    assertEquals(60, board.rules.getMinAllowedTraceHalfWidth(sigNet, 0));
    assertEquals(60, board.rules.getMinAllowedTraceHalfWidth(sigNet, 1));

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    DsnWriter.write(board, out, "min_width_roundtrip", false);
    String written = out.toString(StandardCharsets.UTF_8);
    assertTrue(written.contains("(min_width "), "exported DSN should contain min_width rules");

    RoutingBoard reloaded = loadBoard(written);
    int reloadedPwr = reloaded.rules.nets.get("PWR", 1).netNumber;
    int reloadedSig = reloaded.rules.nets.get("SIG", 1).netNumber;
    assertEquals(95, reloaded.rules.getMinAllowedTraceHalfWidth(reloadedPwr, 0));
    assertEquals(110, reloaded.rules.getMinAllowedTraceHalfWidth(reloadedPwr, 1));
    assertEquals(60, reloaded.rules.getMinAllowedTraceHalfWidth(reloadedSig, 0));
  }

  @Test
  void pinNeckdownAndNeckHalfWidthRespectPerNetClassFloor() {
    String dsn =
        """
        (pcb pin_neck_floor
          (resolution um 1)
          (unit um)
          (structure
            (layer top (type signal))
            (boundary (rect pcb 0 0 20000 10000))
            (via V)
            (rule (width 250) (clearance 150)))
          (placement
            (component C
              (place P1 4000 5000 front 0)
              (place P2 8000 5000 front 0)
              (place S1 12000 5000 front 0)
              (place S2 16000 5000 front 0)))
          (library
            (image C (pin FINE 1 0 0))
            (padstack FINE (shape (rect top -70 -70 70 70)))
            (padstack V (shape (circle top 500)) (attach off)))
          (network
            (net PWR (pins P1-1 P2-1))
            (net SIG (pins S1-1 S2-1))
            (class power PWR
              (circuit (use_via V))
              (rule (width 250) (min_width 190) (clearance 150)))
            (class signal SIG
              (circuit (use_via V))
              (rule (width 250) (clearance 150)))))
        """;

    RoutingBoard board = loadBoard(dsn);
    int pwrNet = board.rules.nets.get("PWR", 1).netNumber;
    int sigNet = board.rules.nets.get("SIG", 1).netNumber;
    Pin pwrPin = findPin(board, "P1");
    Pin sigPin = findPin(board, "S1");

    // Pad is 140 um wide (raw pin neckdown half-width = 69), but PWR enforces 190 um (half = 95).
    assertEquals(95, pwrPin.getTraceNeckdownHalfwidth(0, pwrNet));
    assertEquals(95, pwrPin.getTraceNeckdownHalfwidth(0));
    // SIG has no per-class floor and still necks down to the 140 um pad.
    assertEquals(69, sigPin.getTraceNeckdownHalfwidth(0, sigNet));

    RouterSettings settings = new RouterSettings();
    settings.setNeckWidthUm(0);
    assertEquals(95, AutorouteControl.neckHalfWidth(board, settings, pwrNet, 0));
    assertEquals(0, AutorouteControl.neckHalfWidth(board, settings, sigNet, 0));

    settings.setNeckWidthUm(100);
    assertEquals(95, AutorouteControl.neckHalfWidth(board, settings, pwrNet, 0));
    assertEquals(50, AutorouteControl.neckHalfWidth(board, settings, sigNet, 0));
  }

  @Test
  void fanoutMicroNeckdownClampsPercentageStepsAtClassMinWidth() {
    // PWR has nominal width 250 um (half = 125) and min_width 190 um (half = 95).
    // Two fixed obstacle traces on net OBS create a narrow gate right next to pad A-1 (200 um).
    // Clearance is 150 um. Center-to-center distance from gate traces (y=5000 +/- 400, half=150)
    // leaves a clear slot of 800 - 2*150 - 2*150 = 200 um, which fits 190 um (half=95) and
    // 198 um (half=99) but NOT 250 um (half=125).
    // Note that 3/4 * 125 = 93 < 95, 3/5 * 125 = 75 < 95, and 1/2 * 125 = 62 < 95:
    // without clamping, percentage narrowing would either drop to 150 um or skip 190 um entirely.
    String dsn =
        """
        (pcb micro_neck_floor
          (resolution um 1)
          (unit um)
          (structure
            (layer top (type signal))
            (boundary (rect pcb 0 0 12000 10000))
            (via V)
            (rule (width 250) (clearance 150)))
          (placement
            (component C
              (place A 3000 5000 front 0)
              (place B 9000 5000 front 0)
              (place O1 4000 2000 front 0)
              (place O2 4000 8000 front 0)))
          (library
            (image C (pin P 1 0 0))
            (padstack P (shape (rect top -100 -100 100 100)))
            (padstack V (shape (circle top 500)) (attach off)))
          (network
            (net PWR (pins A-1 B-1))
            (net OBS (pins O1-1 O2-1))
            (class power PWR
              (circuit (use_via V))
              (rule (width 250) (min_width 190) (clearance 150)))
            (class obstacle OBS
              (circuit (use_via V))
              (rule (width 300) (clearance 150)))))
        """;

    RoutingBoard board = loadBoard(dsn);
    int pwrNet = board.rules.nets.get("PWR", 1).netNumber;
    int obsNet = board.rules.nets.get("OBS", 1).netNumber;
    int obsClearance = board.rules.nets.get(obsNet).getNetClass().getTraceClearanceClass();

    // Place two fixed vertical obstacle fences on OBS at x=3350, leaving a 192 um clear corridor
    // around y=5000 (right inside pad A's neckdown zone): fits 190 um (half=95) clamped
    // micro-neckdown, but neither 250 um nominal nor 198 um pin neckdown.
    board.insertTraceWithoutCleaning(
        new Polyline(new Point[] {new IntPoint(3350, 2000), new IntPoint(3350, 4604)}),
        0,
        150,
        new int[] {obsNet},
        obsClearance,
        FixedState.USER_FIXED);
    board.insertTraceWithoutCleaning(
        new Polyline(new Point[] {new IntPoint(3350, 5396), new IntPoint(3350, 8000)}),
        0,
        150,
        new int[] {obsNet},
        obsClearance,
        FixedState.USER_FIXED);

    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.setNeckWidthUm(0);
    settings.setAutomaticNeckdown(true);

    StoppableThread thread =
        new StoppableThread() {
          @Override
          protected void threadAction() {}
        };
    Pin pinA = findPin(board, "A");
    AutorouteControl ctrl = new AutorouteControl(board, pwrNet, settings);
    AutorouteEngine engine =
        board.initAutoroute(pwrNet, ctrl.traceClearanceClassIndex, thread, null, false);
    AutorouteAttemptResult routed =
        engine.autorouteConnection(
            pinA.getConnectedSet(pwrNet),
            pinA.getUnconnectedSet(pwrNet),
            ctrl,
            new TreeSet<>(),
            null);
    assertEquals(AutorouteAttemptState.ROUTED, routed.state);

    int minObservedHalfWidth = Integer.MAX_VALUE;
    int pwrTraceCount = 0;
    for (Item item : board.getItems()) {
      if (item instanceof Trace trace && trace.containsNet(pwrNet)) {
        pwrTraceCount++;
        minObservedHalfWidth = Math.min(minObservedHalfWidth, trace.getHalfWidth());
      }
    }
    assertTrue(pwrTraceCount > 0, "PWR should be routed");
    assertTrue(
        minObservedHalfWidth >= 95,
        "PWR trace half-width must stay >= 95 (0.19 mm), got " + minObservedHalfWidth);
  }

  @Test
  void kicadDruTrackWidthRulesSetMinTraceHalfWidthAndSplitNetClasses() {
    String dsn =
        """
        (pcb dru_track_width
          (resolution um 1)
          (unit um)
          (structure
            (layer F.Cu (type signal))
            (layer B.Cu (type signal))
            (boundary (rect pcb 0 0 20000 10000))
            (via V)
            (rule (width 250) (clearance 150)))
          (placement
            (component C
              (place A1 4000 5000 front 0)
              (place A2 8000 5000 front 0)
              (place B1 12000 5000 front 0)
              (place B2 16000 5000 front 0)))
          (library
            (image C (pin P 1 0 0))
            (padstack P (shape (circle F.Cu 300)))
            (padstack V (shape (circle F.Cu 500)) (shape (circle B.Cu 500)) (attach off)))
          (network
            (net PWR_A (pins A1-1 A2-1))
            (net PWR_B (pins B1-1 B2-1))
            (class Power PWR_A PWR_B
              (circuit (use_via V))
              (rule (width 250) (clearance 150)))))
        """;

    RoutingBoard board = loadBoard(dsn);
    KiCadDesignRules dru =
        KiCadDesignRules.parse(
            """
            (version 1)
            (rule "pwr_a_min"
              (condition "A.Type == 'Track' && A.NetName == 'PWR_A'")
              (constraint track_width (min 0.19mm)))
            (rule "pwr_a_bottom"
              (layer B.Cu)
              (condition "A.Type == 'Track' && A.NetName == 'PWR_A'")
              (constraint track_width (min 0.22mm)))
            """,
            "power.kicad_dru");

    KiCadDesignRulesTranslator.Result result = KiCadDesignRulesTranslator.apply(board, dru);
    assertEquals(2, result.translatedRules());
    assertEquals(List.of("Power", "Power_2"), result.splitNetClasses().get("Power"));

    Net pwrA = board.rules.nets.get("PWR_A", 1);
    Net pwrB = board.rules.nets.get("PWR_B", 1);
    assertNotEquals(pwrA.getNetClass(), pwrB.getNetClass());
    assertEquals(95, board.rules.getMinAllowedTraceHalfWidth(pwrA.netNumber, 0));
    assertEquals(110, board.rules.getMinAllowedTraceHalfWidth(pwrA.netNumber, 1));
    assertEquals(0, board.rules.getMinAllowedTraceHalfWidth(pwrB.netNumber, 0));
    assertEquals(0, board.rules.getMinAllowedTraceHalfWidth(pwrB.netNumber, 1));
  }
}
