package mars.tools;

import mars.Globals;
import mars.simulator.Exceptions;
import mars.simulator.Simulator;
import mars.simulator.SimulatorNotice;

import mars.mips.hardware.AccessNotice;
import mars.mips.hardware.Coprocessor0;
import mars.mips.hardware.Memory;
import mars.mips.hardware.MemoryAccessNotice;
import mars.mips.hardware.RegisterAccessNotice;
import mars.mips.hardware.RegisterFile;

import mars.util.Binary;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.border.TitledBorder;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Observable;
import java.util.Observer;

/**
 * CP0 / exception visualizer implemented as {@link MarsTool} + {@link JDialog} only.
 *
 * Extending AbstractMarsToolAndApplication would also extend {@link javax.swing.JFrame}; MARS eagerly
 * instantiates every tool once at startup, which produces extra invisible frames and has been flaky on
 * recent JDK/Swing combos. Hosting everything in one dialog avoids that.
 */
@SuppressWarnings("deprecation")
public class ExceptionInterruptVisualizer implements MarsTool, Observer {

    private static final long serialVersionUID = 1L;

    /** One live dialog globally (menu click brings it forward rather than spawning duplicates). */
    private static volatile JDialog visibleDialog;

    private static volatile ExceptionInterruptVisualizer boundInstance;

    private static final int UM_BIT_POSITION = 4;

    private volatile boolean mipsObserversAttached;

    private JDialog dialogRef;
    private JButton connectToggleButton;

    private volatile int pcWriteCounter;
    // previousExl and previousPcWritten are only read/written on the EDT (inside refreshGui).
    private boolean previousExl;

    private JLabel[] ribbon;
    private JLabel bannerMain;
    private JLabel bannerMeta;

    private final JLabel lblHexStatus = monospace("$12 --");
    private final JLabel lblHexCause = monospace("$13 --");
    private final JLabel lblHexEpc = monospace("$14 --");
    private final JLabel lblHexVaddr = monospace("$08 --");
    private final JLabel lblDecodeStatus = subtle("Disconnected - click Connect to MIPS.");
    private final JLabel lblDecodeCause = subtle("");

    private final PipelineBanner pipeline = new PipelineBanner();
    private final ArrayList<EventRecord> journal = new ArrayList<>();
    private final JournalModel journalModel;
    private JTable journalTable;

    private Timer animationTimer;
    private Timer ribbonFadeTimer;
    private Timer bannerFlashTimer;
    private int   bannerFlashPhase;

    private BitBadgesPanel statusBitsPanel;
    private BitBadgesPanel causeBitsPanel;

    // Advanced panels
    private ExlWaveformPanel  exlWaveform;
    private ExcHistogramPanel excHistogram;
    private LatencyPanel      latencyPanel;
    private MemMapPanel       memMapPanel;

    // v6 panels
    private StackDepthPanel   stackDepthPanel;
    private StackMapPanel     stackMapPanel;
    private MemHeatmapPanel   memHeatmapPanel;
    private CpuGaugePanel     cpuGaugePanel;

    // Latency tracking (EDT-only)
    private int exlRisePcCount;

    private int lastSnapshotStatus = -1;
    private int lastSnapshotCause = -1;
    private int lastSnapshotEpc = -1;
    private int lastSnapshotVaddr = -1;

    public ExceptionInterruptVisualizer() {
        journalModel = new JournalModel(journal);
    }

    private static JLabel monospace(String s) {
        JLabel l = new JLabel(s);
        l.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        return l;
    }

    private static JLabel subtle(String s) {
        JLabel l = new JLabel(s);
        l.setForeground(new Color(70, 70, 70));
        return l;
    }

    @Override
    public String getName() {
        return "Exception & Interrupt Visualizer";
    }

    @Override
    public void action() {
        Runnable work = () -> {
            try {
                if (visibleDialog != null && visibleDialog.isDisplayable()) {
                    visibleDialog.setVisible(true);
                    visibleDialog.toFront();
                    visibleDialog.requestFocus();
                    return;
                }
                openFreshDialogFor(this);
            } catch (Throwable ex) {
                showFailure(ex);
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            work.run();
        } else {
            SwingUtilities.invokeLater(work);
        }
    }

    private void showFailure(Throwable ex) {
        ex.printStackTrace();
        StringWriter sw = new StringWriter();
        ex.printStackTrace(new PrintWriter(sw));
        String msg = sw.toString();
        int cap = 3500;
        if (msg.length() > cap) {
            msg = msg.substring(0, cap) + "\n...[truncated]";
        }
        Component owner = Globals.getGui();
        JOptionPane.showMessageDialog(owner,
                "Could not open " + getName() + ": " + ex + "\n\n" + msg,
                getName(), JOptionPane.ERROR_MESSAGE);
    }

    private static synchronized void openFreshDialogFor(ExceptionInterruptVisualizer viz) {
        JFrame mars = Globals.getGui();
        JDialog dlg = mars != null ? new JDialog(mars, viz.getName(), false) : new JDialog((Frame) null, viz.getName(), false);
        dlg.setModalExclusionType(Dialog.ModalExclusionType.NO_EXCLUDE);

        viz.dialogRef = dlg;
        visibleDialog = dlg;
        boundInstance = viz;

        dlg.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                viz.disposeShell();
            }
        });
        dlg.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);

        JPanel root = new JPanel(new BorderLayout(6, 6));
        EmptyBorder eb = new EmptyBorder(6, 6, 6, 6);
        root.setBorder(eb);

        root.add(viz.makeHeadingRibbon(), BorderLayout.NORTH);
        root.add(viz.buildMainPanel(), BorderLayout.CENTER);
        root.add(viz.makeToolStrip(), BorderLayout.SOUTH);

        dlg.setContentPane(root);

        Simulator.getInstance().addObserver(viz);

        viz.animationTimer = new Timer(320, ae -> SwingUtilities.invokeLater(viz.pipeline::tick));
        viz.animationTimer.start();

        SwingUtilities.invokeLater(() -> {
            viz.resetRunState();
            viz.refreshGui();
        });

        dlg.pack();
        dlg.setMinimumSize(new Dimension(640, 460));
        dlg.setSize(840, 580);
        dlg.setLocationRelativeTo(mars != null ? mars : null);
        dlg.setVisible(true);
        dlg.toFront();
    }

    private JComponent makeHeadingRibbon() {
        JLabel heading = new JLabel("Watch CP0, USER KERNEL mode, syscall vs fault traps, dispatch, pipeline cue.");
        heading.setHorizontalAlignment(JLabel.CENTER);
        heading.setFont(heading.getFont().deriveFont(Font.PLAIN, 18f));
        Box bx = Box.createHorizontalBox();
        bx.add(Box.createHorizontalGlue());
        bx.add(heading);
        bx.add(Box.createHorizontalGlue());
        return bx;
    }

    private JComponent makeToolStrip() {
        Box row = Box.createHorizontalBox();
        TitledBorder tc = new TitledBorder("Tool control");
        tc.setTitleJustification(TitledBorder.CENTER);

        JPanel wrap = new JPanel();
        wrap.setLayout(new BorderLayout());
        JPanel inner = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 4));
        inner.setBorder(tc);

        connectToggleButton = new JButton("Connect to MIPS");
        connectToggleButton.addActionListener(e -> toggleMipsObservers());
        connectToggleButton.setToolTipText("Hook/unhook CP0 and PC observable updates");

        JButton reset = new JButton("Reset counters");
        reset.addActionListener(e -> {
            resetRunState();
            refreshGui();
        });

        JButton close = new JButton("Close");
        close.addActionListener(e -> {
            if (dialogRef != null) {
                dialogRef.dispose();
            }
        });

        inner.add(connectToggleButton);
        inner.add(reset);
        inner.add(close);
        wrap.add(inner, BorderLayout.CENTER);
        row.add(Box.createHorizontalGlue());
        row.add(wrap);
        row.add(Box.createHorizontalGlue());
        return row;
    }

    private void toggleMipsObservers() {
        if (mipsObserversAttached) {
            detachMipsObservers();
            connectToggleButton.setText("Connect to MIPS");
        } else {
            attachMipsObservers();
            connectToggleButton.setText("Disconnect from MIPS");
        }
    }

    private void attachMipsObservers() {
        synchronized (Globals.memoryAndRegistersLock) {
            Coprocessor0.addRegistersObserver(this);
            RegisterFile.getProgramCounterRegister().addObserver(this);
            Memory.getInstance().addObserver(this);
        }
        mipsObserversAttached = true;
    }

    private void detachMipsObservers() {
        if (!mipsObserversAttached) {
            return;
        }
        synchronized (Globals.memoryAndRegistersLock) {
            Coprocessor0.deleteRegistersObserver(this);
            RegisterFile.getProgramCounterRegister().deleteObserver(this);
            Memory.getInstance().deleteObserver(this);
        }
        mipsObserversAttached = false;
    }

    private void disposeShell() {
        if (animationTimer != null) {
            animationTimer.stop();
            animationTimer = null;
        }
        if (ribbonFadeTimer != null) {
            ribbonFadeTimer.stop();
            ribbonFadeTimer = null;
        }
        if (bannerFlashTimer != null) {
            bannerFlashTimer.stop();
            bannerFlashTimer = null;
        }
        if (cpuGaugePanel != null) { cpuGaugePanel.stopTimer(); }
        detachMipsObservers();
        Simulator.getInstance().deleteObserver(this);
        synchronized (ExceptionInterruptVisualizer.class) {
            if (visibleDialog == dialogRef) {
                visibleDialog = null;
            }
            if (boundInstance == this) {
                boundInstance = null;
            }
        }
        dialogRef = null;
    }

    @Override
    public void update(Observable o, Object arg) {
        if (arg instanceof SimulatorNotice) {
            SimulatorNotice sn = (SimulatorNotice) arg;
            if (sn.getAction() == SimulatorNotice.SIMULATOR_START) {
                SwingUtilities.invokeLater(() -> {
                    resetRunState();
                    refreshGui();
                });
            }
            return;
        }
        if (!(arg instanceof AccessNotice)) {
            return;
        }
        AccessNotice notice = (AccessNotice) arg;
        if (!notice.accessIsFromMIPS()) {
            return;
        }
        if (notice instanceof MemoryAccessNotice) {
            MemoryAccessNotice man = (MemoryAccessNotice) notice;
            if (memHeatmapPanel != null) {
                memHeatmapPanel.record(man.getAddress(),
                        man.getAccessType() == AccessNotice.WRITE);
            }
            return;
        }
        if (!(notice instanceof RegisterAccessNotice)) {
            return;
        }
        RegisterAccessNotice ran = (RegisterAccessNotice) notice;
        if (ran.getAccessType() != AccessNotice.WRITE) {
            return;
        }
        handleRegisterWrite(ran);
        SwingUtilities.invokeLater(this::refreshGui);
    }

    private void handleRegisterWrite(RegisterAccessNotice ran) {
        if ("pc".equals(ran.getRegisterName())) {
            pcWriteCounter++;
            if (cpuGaugePanel != null) cpuGaugePanel.tick();
        }
    }

    private void appendJournalRow(EventTone tone, int approxStep, int epc, int targetPc, String note) {
        synchronized (journal) {
            journal.add(new EventRecord(tone, approxStep, epc, targetPc, note));
            int last = journal.size() - 1;
            journalModel.fireTableRowsInserted(last, last);
        }
    }

    private int extractExcCode() {
        return (Coprocessor0.getValue(Coprocessor0.CAUSE) >> 2) & 0x1F;
    }

    private String describeCode(int code) {
        if (code == Exceptions.ADDRESS_EXCEPTION_LOAD) {
            return "address error (load); BadVAddr=" + Binary.intToHexString(Coprocessor0.getValue(Coprocessor0.VADDR));
        }
        if (code == Exceptions.ADDRESS_EXCEPTION_STORE) {
            return "address error (store); BadVAddr=" + Binary.intToHexString(Coprocessor0.getValue(Coprocessor0.VADDR));
        }
        if (code == Exceptions.SYSCALL_EXCEPTION) {
            return "syscall (intentional trap)";
        }
        if (code == Exceptions.BREAKPOINT_EXCEPTION) {
            return "breakpoint";
        }
        if (code == Exceptions.RESERVED_INSTRUCTION_EXCEPTION) {
            return "reserved / illegal instruction";
        }
        if (code == Exceptions.ARITHMETIC_OVERFLOW_EXCEPTION) {
            return "arithmetic overflow";
        }
        if (code == Exceptions.TRAP_EXCEPTION) {
            return "trap";
        }
        return "other code " + code;
    }

    private void resetRunState() {
        synchronized (journal) {
            journal.clear();
            journalModel.fireTableDataChanged();
        }
        pcWriteCounter = 0;
        previousExl    = false;
        exlRisePcCount = 0;
        pipeline.resetVisual();
        ribbonResetPale();
        if (exlWaveform  != null) exlWaveform.reset();
        if (excHistogram != null) excHistogram.reset();
        if (latencyPanel != null) latencyPanel.reset();
        if (memMapPanel      != null) memMapPanel.reset();
        if (stackDepthPanel  != null) stackDepthPanel.reset();
        if (stackMapPanel    != null) stackMapPanel.reset();
        if (memHeatmapPanel  != null) memHeatmapPanel.reset();
        if (cpuGaugePanel    != null) cpuGaugePanel.reset();
        lastSnapshotStatus = lastSnapshotCause = lastSnapshotEpc = lastSnapshotVaddr = -1;
    }

    private void refreshGui() {
        int status = Coprocessor0.getValue(Coprocessor0.STATUS);
        int cause  = Coprocessor0.getValue(Coprocessor0.CAUSE);
        int epc    = Coprocessor0.getValue(Coprocessor0.EPC);
        int vaddr  = Coprocessor0.getValue(Coprocessor0.VADDR);

        lblHexStatus.setText(Binary.intToHexString(status));
        lblHexCause.setText(Binary.intToHexString(cause));
        lblHexEpc.setText(Binary.intToHexString(epc));
        lblHexVaddr.setText(Binary.intToHexString(vaddr));

        boolean ie  = Binary.bitValue(status, 0) == 1;
        boolean exl = Binary.bitValue(status, Coprocessor0.EXCEPTION_LEVEL) == 1;
        boolean um  = Binary.bitValue(status, UM_BIT_POSITION) == 1;

        // ---- EXL transition detection (EDT, CP0 already fully settled) ----
        if (exl && !previousExl) {
            int excCode = (cause >> 2) & 0x1F;
            EventTone tone = (excCode == Exceptions.SYSCALL_EXCEPTION
                    || excCode == Exceptions.BREAKPOINT_EXCEPTION)
                    ? EventTone.INTENTIONAL : EventTone.FAULT;
            appendJournalRow(tone, pcWriteCounter, epc,
                    Memory.exceptionHandlerAddress, describeCode(excCode));
            pipeline.armSquashWave();
            highlightRibbon(3);
            scheduleRibbonReset();
            flashBanner(true);
            exlRisePcCount = pcWriteCounter;
            if (exlWaveform  != null) exlWaveform.pushSample(true);
            if (excHistogram != null) excHistogram.record(excCode);
            if (latencyPanel != null) latencyPanel.onEntry(pcWriteCounter);
        } else if (!exl && previousExl) {
            appendJournalRow(EventTone.RECOVERY, pcWriteCounter, epc,
                    RegisterFile.getProgramCounter(),
                    "EXL cleared (eret / return from handler)");
            pipeline.markReturnWave();
            highlightRibbon(ribbon == null ? 0 : ribbon.length - 1);
            scheduleRibbonReset();
            flashBanner(false);
            if (exlWaveform  != null) exlWaveform.pushSample(false);
            if (latencyPanel != null) latencyPanel.onEret(pcWriteCounter);
        } else {
            if (exlWaveform != null) exlWaveform.pushSample(exl);
        }
        previousExl = exl;
        // -------------------------------------------------------------------

        lblDecodeStatus.setText(String.format("IE=%s  EXL=%s  UM=%s   PC_writes~=%d",
                yn(ie), yn(exl), yn(um), pcWriteCounter));
        lblDecodeCause.setText("ExcCode " + ((cause >> 2) & 0x1F) + ": "
                + describeCode((cause >> 2) & 0x1F));

        maybeFlashRow(status != lastSnapshotStatus, lblHexStatus);
        maybeFlashRow(cause  != lastSnapshotCause,  lblHexCause);
        maybeFlashRow(epc    != lastSnapshotEpc,    lblHexEpc);
        maybeFlashRow(vaddr  != lastSnapshotVaddr,  lblHexVaddr);

        lastSnapshotStatus = status;
        lastSnapshotCause  = cause;
        lastSnapshotEpc    = epc;
        lastSnapshotVaddr  = vaddr;

        if (statusBitsPanel != null) statusBitsPanel.update(status);
        if (causeBitsPanel  != null) causeBitsPanel.update(cause);

        bannerMain.setText(exl ? "KERNEL MODE" : "USER MODE");
        if (bannerFlashTimer == null) {
            bannerMain.setBackground(exl ? new Color(255, 220, 220) : new Color(218, 240, 255));
        }

        int pcLive = RegisterFile.getProgramCounter();
        String live = String.format("PC=%s  vector=%s",
                Binary.intToHexString(pcLive),
                Binary.intToHexString(Memory.exceptionHandlerAddress));
        bannerMeta.setText("<html><div style=\"text-align:right\">" + escapeHtml(live) + "<br/>"
                + "<span style=\"font-size:11px;color:#444\">Use Tool control buttons below "
                + "to Connect / Disconnect from MIPS observers.</span></div></html>");
        pipeline.repaint();
        if (memMapPanel != null) memMapPanel.setPc(pcLive);

        int spLive = RegisterFile.getValue(29); // $sp = register 29
        if (stackDepthPanel != null) stackDepthPanel.pushSp(spLive);
        if (stackMapPanel   != null) stackMapPanel.refresh(spLive);
    }

    private static String yn(boolean v) {
        return v ? "ON" : "OFF";
    }

    private void maybeFlashRow(boolean changed, JLabel cell) {
        if (!changed) {
            return;
        }
        Color prior = cell.getBackground();
        boolean wasOpaque = cell.isOpaque();
        cell.setOpaque(true);
        cell.setBackground(new Color(255, 255, 153));
        Timer once = new Timer(180, ae -> {
            cell.setBackground(prior);
            cell.setOpaque(wasOpaque);
            ((Timer) ae.getSource()).stop();
        });
        once.setRepeats(false);
        once.start();
    }

    private void highlightRibbon(int index) {
        if (ribbon == null || index < 0 || index >= ribbon.length) {
            return;
        }
        for (int i = 0; i < ribbon.length; i++) {
            styleRibbonChip(ribbon[i], i == index);
        }
    }

    private void ribbonResetPale() {
        if (ribbon == null) {
            return;
        }
        for (JLabel chip : ribbon) {
            styleRibbonChip(chip, false);
        }
    }

    private void scheduleRibbonReset() {
        if (ribbonFadeTimer != null) {
            ribbonFadeTimer.stop();
        }
        ribbonFadeTimer = new Timer(650, e -> {
            ribbonResetPale();
            ((Timer) e.getSource()).stop();
        });
        ribbonFadeTimer.setRepeats(false);
        ribbonFadeTimer.start();
    }

    /** Three-pulse flash on the mode banner whenever USER<->KERNEL flips. */
    private void flashBanner(boolean nowKernel) {
        if (bannerFlashTimer != null) {
            bannerFlashTimer.stop();
        }
        bannerFlashPhase = 0;
        Color base  = nowKernel ? new Color(255, 220, 220) : new Color(218, 240, 255);
        Color flash = nowKernel ? new Color(255,  60,  60) : new Color( 60, 140, 255);
        bannerMain.setBackground(flash);
        bannerFlashTimer = new Timer(90, e -> {
            bannerFlashPhase++;
            if (bannerFlashPhase >= 6) {
                bannerMain.setBackground(base);
                ((Timer) e.getSource()).stop();
                bannerFlashTimer = null;
                return;
            }
            bannerMain.setBackground(bannerFlashPhase % 2 == 0 ? flash : base);
        });
        bannerFlashTimer.setRepeats(true);
        bannerFlashTimer.start();
    }

    private static void styleRibbonChip(JLabel chip, boolean hot) {
        chip.setOpaque(true);
        if (hot) {
            chip.setBackground(new Color(186, 233, 165));
            chip.setBorder(BorderFactory.createLineBorder(new Color(70, 120, 40), 2));
        } else {
            chip.setBackground(Color.WHITE);
            chip.setBorder(BorderFactory.createLineBorder(new Color(190, 190, 190)));
        }
    }

    private JComponent buildMainPanel() {
        bannerMain = labeledBanner("USER MODE", 24f);
        bannerMeta = labeledBanner("<html>Use <b>Connect to MIPS</b> in Tool control strip below "
                + "before running your program.</html>", 12f);

        JPanel north = new JPanel(new BorderLayout(4, 4));
        north.setBorder(new EmptyBorder(4, 4, 4, 4));
        north.add(bannerMain, BorderLayout.CENTER);
        north.add(bannerMeta, BorderLayout.EAST);

        JPanel flow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        String[] titles = {
                "1 Normal path",
                "2 Save EPC / Cause",
                "3 STATUS.EXL=1",
                "4 Jump to vector",
                "5 Handler",
                "6 EXL clear / resume"
        };
        ribbon = new JLabel[titles.length];
        for (int i = 0; i < titles.length; i++) {
            ribbon[i] = new JLabel("<html><div style='width:120px'>" + titles[i] + "</div></html>");
            ribbon[i].setFont(ribbon[i].getFont().deriveFont(Font.PLAIN, 11f));
            styleRibbonChip(ribbon[i], false);
            flow.add(ribbon[i]);
            if (i + 1 < titles.length) {
                JLabel arrow = new JLabel(">>");
                arrow.setForeground(Color.GRAY);
                flow.add(arrow);
            }
        }
        flow.setBorder(BorderFactory.createTitledBorder("Exception flow tracker"));

        // STATUS bit breakdown: IE EXL ERL UM IM0..IM7
        statusBitsPanel = new BitBadgesPanel(
                new String[]{"IE",  "EXL", "ERL", "UM",
                             "IM0", "IM1", "IM2", "IM3",
                             "IM4", "IM5", "IM6", "IM7"},
                new int[]   {  0,     1,     2,     4,
                               8,     9,    10,    11,
                              12,    13,    14,    15},
                false);
        // CAUSE bit breakdown: ExcCode (multi-bit) + IP0..IP7 + BD
        causeBitsPanel = new BitBadgesPanel(
                new String[]{"ExcCode", "IP0", "IP1", "IP2", "IP3",
                             "IP4", "IP5", "IP6", "IP7", "BD"},
                new int[]   {     -1,     8,    9,   10,   11,
                                  12,   13,   14,   15,   31},
                true);

        JPanel cp0 = new JPanel(new GridBagLayout());
        cp0.setBorder(BorderFactory.createTitledBorder("Coprocessor 0"));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill   = GridBagConstraints.HORIZONTAL;

        // Header row
        gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 1;
        cp0.add(subtle("Register"), gbc);
        gbc.gridx = 1;
        cp0.add(subtle("Value"), gbc);

        // STATUS row + badges
        gbc.gridx = 0; gbc.gridy = 1; gbc.gridwidth = 1;
        cp0.add(subtle("STATUS"), gbc);
        gbc.gridx = 1;
        cp0.add(lblHexStatus, gbc);
        gbc.gridx = 0; gbc.gridy = 2; gbc.gridwidth = 2;
        cp0.add(statusBitsPanel, gbc);

        // CAUSE row + badges
        gbc.gridx = 0; gbc.gridy = 3; gbc.gridwidth = 1;
        cp0.add(subtle("CAUSE"), gbc);
        gbc.gridx = 1;
        cp0.add(lblHexCause, gbc);
        gbc.gridx = 0; gbc.gridy = 4; gbc.gridwidth = 2;
        cp0.add(causeBitsPanel, gbc);

        // EPC
        gbc.gridx = 0; gbc.gridy = 5; gbc.gridwidth = 1;
        cp0.add(subtle("EPC"), gbc);
        gbc.gridx = 1;
        cp0.add(lblHexEpc, gbc);

        // BadVAddr
        gbc.gridx = 0; gbc.gridy = 6; gbc.gridwidth = 1;
        cp0.add(subtle("BadVAddr"), gbc);
        gbc.gridx = 1;
        cp0.add(lblHexVaddr, gbc);

        // Decode lines
        gbc.gridx = 0; gbc.gridy = 7; gbc.gridwidth = 2;
        cp0.add(lblDecodeStatus, gbc);
        gbc.gridy = 8;
        cp0.add(lblDecodeCause, gbc);

        JPanel splitter = new JPanel(new GridLayout(1, 2, 8, 0));
        splitter.add(cp0);
        splitter.add(pipeline);
        splitter.setPreferredSize(new Dimension(820, 220));

        journalTable = new JTable(journalModel);
        journalTable.setFillsViewportHeight(true);
        DefaultTableCellRenderer tint = new DefaultTableCellRenderer() {
            @Override
            public Component getTableCellRendererComponent(JTable table, Object value,
                    boolean isSelected, boolean hasFocus, int row, int column) {
                Component comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
                synchronized (journal) {
                    if (row >= 0 && row < journal.size()) {
                        comp.setForeground(journal.get(row).tone.color);
                    }
                }
                return comp;
            }
        };
        int colCountSafe = journalTable.getColumnCount();
        for (int c = 0; c < colCountSafe; c++) {
            journalTable.getColumnModel().getColumn(c).setCellRenderer(tint);
        }
        // ---- Journal tab ----
        JScrollPane journalScroll = new JScrollPane(journalTable);
        journalScroll.setBorder(BorderFactory.createEmptyBorder());
        JButton export = new JButton("Export CSV...");
        export.addActionListener(this::exportCsv);
        JPanel journalTab = new JPanel(new BorderLayout(4, 4));
        journalTab.add(journalScroll, BorderLayout.CENTER);
        JPanel exportRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        exportRow.add(export);
        journalTab.add(exportRow, BorderLayout.SOUTH);

        // ---- Advanced panels ----
        exlWaveform    = new ExlWaveformPanel();
        excHistogram   = new ExcHistogramPanel();
        latencyPanel   = new LatencyPanel();
        memMapPanel    = new MemMapPanel();
        stackDepthPanel = new StackDepthPanel();
        stackMapPanel   = new StackMapPanel();
        memHeatmapPanel = new MemHeatmapPanel();
        cpuGaugePanel   = new CpuGaugePanel();

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Journal",            journalTab);
        tabs.addTab("EXL Waveform",       exlWaveform);
        tabs.addTab("Exc Histogram",      excHistogram);
        tabs.addTab("Latency",            latencyPanel);
        tabs.addTab("Memory Map",         memMapPanel);
        tabs.addTab("Stack Depth",        stackDepthPanel);
        tabs.addTab("Stack Contents",     stackMapPanel);
        tabs.addTab("Mem Heatmap",        memHeatmapPanel);
        tabs.addTab("CPU Gauge",          cpuGaugePanel);
        tabs.setPreferredSize(new Dimension(820, 240));

        JPanel bottomRow = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        bottomRow.add(new JLabel("Pipeline is illustrative (not MARS's internal datapath)."));

        JPanel stack = new JPanel(new BorderLayout(4, 4));
        stack.add(flow, BorderLayout.NORTH);
        JPanel mid = new JPanel(new BorderLayout(4, 4));
        mid.add(splitter, BorderLayout.CENTER);
        mid.add(tabs,     BorderLayout.SOUTH);
        stack.add(mid, BorderLayout.CENTER);

        JPanel rootPanel = new JPanel(new BorderLayout(6, 6));
        rootPanel.add(north,      BorderLayout.NORTH);
        rootPanel.add(stack,      BorderLayout.CENTER);
        rootPanel.add(bottomRow,  BorderLayout.SOUTH);

        JScrollPane scroller = new JScrollPane(rootPanel);
        scroller.setBorder(BorderFactory.createEmptyBorder());
        scroller.getVerticalScrollBar().setUnitIncrement(22);
        scroller.setPreferredSize(new Dimension(900, 560));
        return scroller;
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static JLabel labeledBanner(String text, float size) {
        JLabel l = new JLabel(text);
        l.setOpaque(true);
        l.setFont(l.getFont().deriveFont(Font.BOLD, size));
        l.setBorder(new EmptyBorder(6, 8, 6, 8));
        return l;
    }

    private void exportCsv(ActionEvent evt) {
        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("mars-exception-journal.csv"));
        if (chooser.showSaveDialog(SwingUtilities.getWindowAncestor((Component) evt.getSource())) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        File target = chooser.getSelectedFile();
        synchronized (journal) {
            try (BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(target), StandardCharsets.UTF_8));
                 PrintWriter pw = new PrintWriter(bw)) {
                pw.println("tone,approxPcWrites,epc,targetPc,note");
                for (EventRecord er : journal) {
                    pw.printf("%s,%d,%s,%s,\"%s\"%n",
                            er.tone.name(),
                            er.approxStep,
                            Binary.intToHexString(er.epc),
                            Binary.intToHexString(er.targetPc),
                            er.note.replace("\"", "'"));
                }
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(null, ex.getMessage(), "CSV export failed", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    private enum EventTone {
        FAULT(new Color(160, 0, 0)),
        INTENTIONAL(new Color(0, 90, 160)),
        RECOVERY(new Color(0, 120, 60));

        private final Color color;

        EventTone(Color color) {
            this.color = color;
        }
    }

    private static final class EventRecord {
        private final EventTone tone;
        private final int approxStep;
        private final int epc;
        private final int targetPc;
        private final String note;

        EventRecord(EventTone tone, int approxStep, int epc, int targetPc, String note) {
            this.tone = tone;
            this.approxStep = approxStep;
            this.epc = epc;
            this.targetPc = targetPc;
            this.note = note;
        }
    }

    private static final class JournalModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private static final String[] COLS = {"Kind", "PC_writes~", "EPC", "Target PC", "Annotation"};
        private final ArrayList<EventRecord> backing;

        JournalModel(ArrayList<EventRecord> backing) {
            this.backing = backing;
        }

        @Override
        public int getRowCount() {
            synchronized (backing) {
                return backing.size();
            }
        }

        @Override
        public int getColumnCount() {
            return COLS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLS[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            EventRecord record;
            synchronized (backing) {
                record = backing.get(rowIndex);
            }
            switch (columnIndex) {
                case 0:
                    return record.tone.name();
                case 1:
                    return record.approxStep;
                case 2:
                    return Binary.intToHexString(record.epc);
                case 3:
                    return Binary.intToHexString(record.targetPc);
                case 4:
                    return record.note;
                default:
                    return "";
            }
        }
    }

    /**
     * A row of small coloured pill-badges, one per named bit (or bit-field).
     * Green = 1, light-grey = 0. ExcCode (bitPos = -1) is a 5-bit field rendered as "ExcCode=N".
     */
    private static final class BitBadgesPanel extends JPanel {
        private static final long serialVersionUID = 1L;

        private static final Color ON_BG    = new Color( 80, 190,  80);
        private static final Color OFF_BG   = new Color(215, 215, 215);
        private static final Color ON_FG    = Color.WHITE;
        private static final Color OFF_FG   = new Color( 90,  90,  90);
        private static final Color EXCBG    = new Color( 50, 120, 220);

        private final String[] names;
        private final int[]    bitPos;   // -1 = ExcCode multi-bit field
        private final boolean  hasCause; // whether this panel is for CAUSE (to render ExcCode)
        private final JLabel[] badges;
        private int lastValue = -1;

        BitBadgesPanel(String[] names, int[] bitPos, boolean hasCause) {
            super(new FlowLayout(FlowLayout.LEFT, 3, 2));
            this.names    = names;
            this.bitPos   = bitPos;
            this.hasCause = hasCause;
            this.badges   = new JLabel[names.length];
            for (int i = 0; i < names.length; i++) {
                badges[i] = makeBadge(names[i]);
                add(badges[i]);
            }
        }

        void update(int regValue) {
            if (regValue == lastValue) return;
            lastValue = regValue;
            for (int i = 0; i < badges.length; i++) {
                if (bitPos[i] < 0) {
                    // ExcCode = bits [6:2]
                    int code = (regValue >> 2) & 0x1F;
                    badges[i].setText("ExcCode=" + code);
                    badges[i].setBackground(code != 0 ? EXCBG : OFF_BG);
                    badges[i].setForeground(code != 0 ? Color.WHITE : OFF_FG);
                } else {
                    boolean on = ((regValue >> bitPos[i]) & 1) == 1;
                    badges[i].setText(names[i]);
                    badges[i].setBackground(on ? ON_BG : OFF_BG);
                    badges[i].setForeground(on ? ON_FG : OFF_FG);
                }
            }
        }

        private static JLabel makeBadge(String name) {
            JLabel l = new JLabel(name);
            l.setFont(new Font(Font.MONOSPACED, Font.BOLD, 10));
            l.setOpaque(true);
            l.setBackground(OFF_BG);
            l.setForeground(OFF_FG);
            l.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(new Color(140, 140, 140)),
                    BorderFactory.createEmptyBorder(1, 5, 1, 5)));
            return l;
        }
    }

    // =========================================================================
    // EXL Oscilloscope Waveform
    // =========================================================================
    private static final class ExlWaveformPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int MAX_SAMPLES = 200;
        private final java.util.ArrayDeque<Boolean> samples = new java.util.ArrayDeque<>();

        ExlWaveformPanel() {
            setBorder(BorderFactory.createTitledBorder("EXL bit waveform (oscilloscope view)"));
            setBackground(new Color(20, 20, 30));
        }

        void pushSample(boolean exl) {
            samples.addLast(exl);
            if (samples.size() > MAX_SAMPLES) samples.pollFirst();
            repaint();
        }

        void reset() { samples.clear(); repaint(); }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            int w = getWidth(), h = getHeight();
            int pad = 36;
            int plotW = w - pad * 2;
            int midY = h / 2;
            int ampY = Math.max(12, h / 3);

            // Grid
            g2.setColor(new Color(50, 60, 80));
            for (int x = pad; x < w - pad; x += plotW / 10) {
                g2.drawLine(x, pad / 2, x, h - pad / 2);
            }
            g2.setColor(new Color(60, 80, 60));
            g2.drawLine(pad, midY - ampY, w - pad, midY - ampY); // high line
            g2.drawLine(pad, midY + ampY, w - pad, midY + ampY); // low line

            // Axis labels
            g2.setFont(g2.getFont().deriveFont(Font.PLAIN, 9f));
            g2.setColor(new Color(140, 200, 140));
            g2.drawString("EXL=1", 2, midY - ampY + 4);
            g2.drawString("EXL=0", 2, midY + ampY + 4);

            if (samples.isEmpty()) {
                g2.setColor(new Color(100, 100, 120));
                String hint = "Waiting for EXL transitions...";
                int sw = g2.getFontMetrics().stringWidth(hint);
                g2.drawString(hint, (w - sw) / 2, midY + 4);
                g2.dispose(); return;
            }

            Boolean[] arr = samples.toArray(new Boolean[0]);
            int n = arr.length;
            float step = (float) plotW / Math.max(n - 1, 1);

            g2.setStroke(new BasicStroke(2f));
            g2.setColor(new Color(0, 230, 120));

            int prevX = pad;
            int prevY = arr[0] ? midY - ampY : midY + ampY;
            for (int i = 1; i < n; i++) {
                int cx = pad + (int)(i * step);
                int cy = arr[i] ? midY - ampY : midY + ampY;
                if (cy != prevY) {
                    g2.drawLine(prevX, prevY, cx, prevY); // horizontal segment
                    g2.drawLine(cx,    prevY, cx, cy);    // vertical edge
                }
                prevX = cx; prevY = cy;
            }
            g2.drawLine(prevX, prevY, w - pad, prevY);

            // Cursor dot at latest sample
            g2.setColor(new Color(255, 255, 100));
            g2.fillOval(w - pad - 4, prevY - 4, 8, 8);

            g2.dispose();
        }
    }

    // =========================================================================
    // Exception Frequency Histogram
    // =========================================================================
    private static final class ExcHistogramPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private final int[] counts = new int[32]; // one bucket per ExcCode 0–31
        private static final String[] EXC_NAMES = {
            "Int","Mod","ADEL","ADES","IBE","DBE","Sys","Bp",
            "RI","CpU","Ov","Tr","FPE","?13","?14","?15",
            "?16","?17","?18","?19","?20","?21","?22","?23",
            "?24","?25","?26","?27","?28","?29","?30","?31"
        };
        private static final Color[] BAR_COLORS = {
            new Color(220, 80,  80),  // fault-ish
            new Color(255,160,  60),
            new Color(255,220,  60),
            new Color( 80,200, 120),
            new Color( 60,160, 255),
            new Color(180,  80, 220),
            new Color(255,  80, 160),
            new Color(100, 220, 220),
        };

        ExcHistogramPanel() {
            setBorder(BorderFactory.createTitledBorder("Exception frequency histogram"));
            setBackground(new Color(24, 24, 28));
        }

        void record(int excCode) {
            if (excCode >= 0 && excCode < 32) { counts[excCode]++; repaint(); }
        }
        void reset() { java.util.Arrays.fill(counts, 0); repaint(); }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            int w = getWidth(), h = getHeight();
            int padL = 40, padB = 32, padT = 16, padR = 10;
            int plotW = w - padL - padR;
            int plotH = h - padT - padB;

            // Find max for scaling
            int maxCount = 1;
            for (int c : counts) if (c > maxCount) maxCount = c;

            // Visible buckets = those with count > 0, plus neighbours
            int barW = Math.max(4, plotW / 32);

            for (int i = 0; i < 32; i++) {
                if (counts[i] == 0) continue;
                int barH = (int)((double) counts[i] / maxCount * plotH);
                int x = padL + i * (plotW / 32);
                int y = padT + plotH - barH;
                Color col = BAR_COLORS[i % BAR_COLORS.length];
                GradientPaint gp = new GradientPaint(x, y, col.brighter(), x, y + barH, col.darker());
                g2.setPaint(gp);
                g2.fillRoundRect(x + 1, y, barW - 2, barH, 4, 4);
                g2.setColor(col.brighter());
                g2.drawRoundRect(x + 1, y, barW - 2, barH, 4, 4);

                // Count label
                g2.setFont(g2.getFont().deriveFont(Font.BOLD, 9f));
                g2.setColor(Color.WHITE);
                String cnt = String.valueOf(counts[i]);
                int sw = g2.getFontMetrics().stringWidth(cnt);
                if (barH > 14) g2.drawString(cnt, x + (barW - sw) / 2, y + 11);

                // ExcCode label at bottom
                g2.setFont(g2.getFont().deriveFont(Font.PLAIN, 8f));
                g2.setColor(new Color(200, 200, 200));
                String lbl = EXC_NAMES[i];
                int lw = g2.getFontMetrics().stringWidth(lbl);
                g2.drawString(lbl, x + (barW - lw) / 2, h - padB + 12);
            }

            // Y-axis
            g2.setColor(new Color(120, 120, 140));
            g2.setStroke(new BasicStroke(1f));
            g2.drawLine(padL, padT, padL, padT + plotH);
            g2.drawLine(padL, padT + plotH, w - padR, padT + plotH);
            g2.setFont(g2.getFont().deriveFont(Font.PLAIN, 9f));
            g2.setColor(new Color(160, 160, 180));
            g2.drawString("0", padL - 12, padT + plotH + 3);
            g2.drawString(String.valueOf(maxCount), padL - 24, padT + 8);

            if (maxCount == 1 && java.util.Arrays.stream(counts).sum() == 0) {
                g2.setColor(new Color(100, 100, 120));
                String hint = "No exceptions recorded yet.";
                int sw = g2.getFontMetrics().stringWidth(hint);
                g2.setFont(g2.getFont().deriveFont(12f));
                g2.drawString(hint, (w - sw) / 2, h / 2);
            }

            g2.dispose();
        }
    }

    // =========================================================================
    // Handler Latency Panel
    // =========================================================================
    private static final class LatencyPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private int entryCount = 0;
        private int lastDuration = -1;
        private int minDuration = Integer.MAX_VALUE;
        private int maxDuration = 0;
        private long totalDuration = 0;
        private int totalEvents = 0;
        private final java.util.ArrayDeque<Integer> history = new java.util.ArrayDeque<>();
        private static final int MAX_HIST = 40;
        private int pendingEntry = -1;

        private final JLabel lblLast = stat("Last:  --");
        private final JLabel lblMin  = stat("Min:   --");
        private final JLabel lblMax  = stat("Max:   --");
        private final JLabel lblAvg  = stat("Avg:   --");
        private final JLabel lblCnt  = stat("Count: 0");

        private static JLabel stat(String s) {
            JLabel l = new JLabel(s);
            l.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
            l.setForeground(new Color(200, 220, 255));
            return l;
        }

        LatencyPanel() {
            setLayout(new BorderLayout(6, 6));
            setBorder(BorderFactory.createTitledBorder("Handler latency (PC writes: entry -> eret)"));
            setBackground(new Color(18, 20, 30));

            JPanel stats = new JPanel(new GridLayout(5, 1, 2, 2));
            stats.setBackground(new Color(28, 30, 44));
            stats.setBorder(new EmptyBorder(6, 10, 6, 10));
            stats.add(lblLast); stats.add(lblMin); stats.add(lblMax);
            stats.add(lblAvg);  stats.add(lblCnt);

            BarGraph graph = new BarGraph();
            add(stats, BorderLayout.WEST);
            add(graph,  BorderLayout.CENTER);
        }

        void onEntry(int pcCount) { pendingEntry = pcCount; }
        void onEret(int pcCount) {
            if (pendingEntry < 0) return;
            int dur = pcCount - pendingEntry;
            pendingEntry = -1;
            if (dur < 0) return;
            lastDuration = dur;
            totalEvents++;
            totalDuration += dur;
            if (dur < minDuration) minDuration = dur;
            if (dur > maxDuration) maxDuration = dur;
            history.addLast(dur);
            if (history.size() > MAX_HIST) history.pollFirst();
            updateLabels();
            repaint();
        }

        void reset() {
            pendingEntry = -1; lastDuration = -1;
            minDuration = Integer.MAX_VALUE; maxDuration = 0;
            totalDuration = 0; totalEvents = 0;
            history.clear();
            updateLabels(); repaint();
        }

        private void updateLabels() {
            lblLast.setText(String.format("Last:  %s", lastDuration < 0 ? "--" : lastDuration + " pc-writes"));
            lblMin.setText(String.format("Min:   %s", totalEvents == 0 ? "--" : minDuration + " pc-writes"));
            lblMax.setText(String.format("Max:   %s", totalEvents == 0 ? "--" : maxDuration + " pc-writes"));
            lblAvg.setText(String.format("Avg:   %s", totalEvents == 0 ? "--" :
                    String.format("%.1f pc-writes", (double) totalDuration / totalEvents)));
            lblCnt.setText(String.format("Count: %d", totalEvents));
        }

        private class BarGraph extends JPanel {
            BarGraph() { setBackground(new Color(18, 20, 30)); }
            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                if (history.isEmpty()) {
                    g2.setColor(new Color(80, 80, 100));
                    g2.setFont(g2.getFont().deriveFont(11f));
                    String hint = "No handler exits recorded yet.";
                    int sw = g2.getFontMetrics().stringWidth(hint);
                    g2.drawString(hint, (w - sw) / 2, h / 2);
                    g2.dispose(); return;
                }
                Integer[] arr = history.toArray(new Integer[0]);
                int n = arr.length;
                int maxV = 1; for (int v : arr) if (v > maxV) maxV = v;
                int pad = 20;
                int barW = Math.max(4, (w - pad * 2) / Math.max(n, 1));
                for (int i = 0; i < n; i++) {
                    int bh = (int)((double) arr[i] / maxV * (h - pad * 2));
                    int x = pad + i * barW;
                    int y = h - pad - bh;
                    boolean isLast = i == n - 1;
                    Color c = isLast ? new Color(255, 200, 60) : new Color(60, 140, 255);
                    g2.setColor(c);
                    g2.fillRoundRect(x, y, barW - 2, bh, 3, 3);
                }
                // Axis
                g2.setColor(new Color(80, 100, 140));
                g2.drawLine(pad, h - pad, w - pad, h - pad);
                g2.setColor(new Color(180, 200, 255));
                g2.setFont(g2.getFont().deriveFont(9f));
                g2.drawString("Each bar = one handler invocation", pad, h - 4);
                g2.dispose();
            }
        }
    }

    // =========================================================================
    // Memory Map Panel
    // =========================================================================
    private static final class MemMapPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private int currentPc = Memory.textBaseAddress;

        // Each segment: label, addrLo, addrHi, visual-fraction (must sum to 1.0), color
        // Visual fractions are equal so every segment is clearly visible
        // regardless of real address-space size.
        private static final Object[][] SEGS = {
            {"Reserved\n0x00000000",  0x00000000L, 0x003fffffL, 0.12, new Color( 55,  55,  65)},
            {".text\n0x00400000",     0x00400000L, 0x0fffffffL, 0.20, new Color( 55, 150, 255)},
            {".data\n0x10000000",     0x10000000L, 0x7ffffffeL, 0.20, new Color( 70, 190,  90)},
            {"Stack\n0x7ff00000",     0x7ff00000L, 0x7fffffffL, 0.18, new Color(240, 150,  40)},
            {"Kernel\n0x80000000",    0x80000000L, 0xffffffffL, 0.30, new Color(210,  60,  60)},
        };

        MemMapPanel() {
            setBorder(BorderFactory.createTitledBorder(
                "MIPS memory map — segments sized for visibility, needle = live PC"));
            setBackground(new Color(20, 20, 28));
        }

        void setPc(int pc) { if (pc != currentPc) { currentPc = pc; repaint(); } }
        void reset()       { currentPc = Memory.textBaseAddress; repaint(); }

        /** Map a raw address to an X pixel using the visual-fraction layout. */
        private int addrToX(long addr, int padL, int barW) {
            double frac = 0.0;
            for (Object[] seg : SEGS) {
                long lo  = (Long) seg[1];
                long hi  = (Long) seg[2];
                double vf = (Double) seg[3];
                if (addr <= hi) {
                    // inside this segment
                    double within = (double)(addr - lo) / Math.max(1, hi - lo + 1);
                    frac += within * vf;
                    break;
                }
                frac += vf;
            }
            return padL + (int)(frac * barW);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

            int w = getWidth(), h = getHeight();
            int barH   = 40;
            int barTop = h / 2 - barH / 2 - 4;
            int padL   = 10, padR = 10;
            int barW   = w - padL - padR;

            // Draw segments using visual fractions
            int curX = padL;
            for (Object[] seg : SEGS) {
                double vf  = (Double) seg[3];
                Color  col = (Color)  seg[4];
                int sw = (int)(vf * barW);
                GradientPaint gp = new GradientPaint(
                    curX, barTop,        col.brighter(),
                    curX, barTop + barH, col.darker());
                g2.setPaint(gp);
                g2.fillRect(curX, barTop, sw, barH);
                g2.setColor(new Color(0, 0, 0, 100));
                g2.drawRect(curX, barTop, sw, barH);

                // Two-line label: name on top, address on bottom
                String[] lines = ((String) seg[0]).split("\n");
                g2.setFont(g2.getFont().deriveFont(Font.BOLD, 10f));
                g2.setColor(Color.WHITE);
                int lw0 = g2.getFontMetrics().stringWidth(lines[0]);
                if (lw0 + 4 <= sw) {
                    g2.drawString(lines[0], curX + (sw - lw0) / 2, barTop + barH / 2 - 1);
                }
                g2.setFont(g2.getFont().deriveFont(Font.PLAIN, 8f));
                g2.setColor(new Color(220, 220, 220));
                if (lines.length > 1) {
                    int lw1 = g2.getFontMetrics().stringWidth(lines[1]);
                    if (lw1 + 4 <= sw) {
                        g2.drawString(lines[1], curX + (sw - lw1) / 2, barTop + barH / 2 + 11);
                    }
                }
                curX += sw;
            }

            // PC needle — use the visual-fraction mapping
            long pcL = Integer.toUnsignedLong(currentPc);
            int nx = addrToX(pcL, padL, barW);

            // Shadow
            g2.setColor(new Color(0, 0, 0, 120));
            g2.setStroke(new BasicStroke(4f));
            g2.drawLine(nx + 1, barTop - 14, nx + 1, barTop + barH + 10);

            // Needle
            g2.setColor(new Color(255, 240, 60));
            g2.setStroke(new BasicStroke(2.5f));
            g2.drawLine(nx, barTop - 14, nx, barTop + barH + 10);

            // Arrow head pointing down into bar
            int[] ax = {nx - 7, nx + 7, nx};
            int[] ay = {barTop - 14, barTop - 14, barTop - 3};
            g2.fillPolygon(ax, ay, 3);

            // PC hex label above needle
            g2.setFont(g2.getFont().deriveFont(Font.BOLD, 11f));
            String pcLbl = Binary.intToHexString(currentPc);
            int plw = g2.getFontMetrics().stringWidth(pcLbl);
            int plx = Math.min(Math.max(nx - plw / 2, padL), w - padR - plw);
            // Background pill for readability
            g2.setColor(new Color(0, 0, 0, 160));
            g2.fillRoundRect(plx - 3, barTop - 32, plw + 6, 16, 6, 6);
            g2.setColor(new Color(255, 240, 60));
            g2.drawString(pcLbl, plx, barTop - 20);

            // Segment address ticks below bar
            g2.setFont(g2.getFont().deriveFont(Font.PLAIN, 8f));
            g2.setColor(new Color(140, 140, 160));
            curX = padL;
            for (Object[] seg : SEGS) {
                double vf  = (Double) seg[3];
                int sw = (int)(vf * barW);
                long lo = (Long) seg[1];
                String addr = String.format("%08X", lo);
                g2.drawString(addr, curX, barTop + barH + 14);
                g2.setColor(new Color(80, 80, 100));
                g2.drawLine(curX, barTop + barH, curX, barTop + barH + 4);
                g2.setColor(new Color(140, 140, 160));
                curX += sw;
            }

            g2.dispose();
        }
    }

    // =========================================================================
    // Stack Depth Graph — line graph of $sp over time
    // Fix: use a static drawGraph() method to avoid non-static inner class
    //      bridge-accessor issues (which caused silent paintComponent failures).
    // =========================================================================
    private static final class StackDepthPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int MAX_SAMPLES = 300;
        // Package-visible so the static drawGraph method (same class) can read them
        final java.util.ArrayDeque<Integer> spSamples = new java.util.ArrayDeque<>();
        int initialSp    = Integer.MIN_VALUE;
        int maxDepthBytes = 0;

        private final JLabel lblCur   = spStat("SP:    --");
        private final JLabel lblInit  = spStat("Init:  --");
        private final JLabel lblDepth = spStat("Used:  0 B");
        private final JLabel lblMax   = spStat("Max:   0 B");

        private static JLabel spStat(String t) {
            JLabel l = new JLabel(t);
            l.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            l.setForeground(new Color(180, 220, 255));
            return l;
        }

        StackDepthPanel() {
            setLayout(new BorderLayout(4, 4));
            setBorder(BorderFactory.createTitledBorder("Stack pointer ($sp) depth over time"));
            setBackground(new Color(15, 18, 28));

            JPanel stats = new JPanel(new GridLayout(4, 1, 2, 4));
            stats.setBackground(new Color(22, 26, 38));
            stats.setBorder(new EmptyBorder(6, 8, 6, 8));
            stats.add(lblCur); stats.add(lblInit); stats.add(lblDepth); stats.add(lblMax);
            add(stats, BorderLayout.WEST);

            // Use an explicit owner reference so the static drawGraph can be called
            // safely from an anonymous subclass without bridge-accessor bytecode.
            final StackDepthPanel owner = this;
            JPanel graph = new JPanel() {
                @Override protected void paintComponent(Graphics g) {
                    super.paintComponent(g);
                    StackDepthPanel.drawGraph(g, owner, getWidth(), getHeight());
                }
            };
            graph.setBackground(new Color(15, 18, 28));
            add(graph, BorderLayout.CENTER);
        }

        void pushSp(int sp) {
            // Accept any non-default value; 0x7fffeffc is the normal MIPS initial $sp
            if (initialSp == Integer.MIN_VALUE) initialSp = sp;
            spSamples.addLast(sp);
            if (spSamples.size() > MAX_SAMPLES) spSamples.pollFirst();
            int depth = initialSp - sp;
            if (depth > maxDepthBytes) maxDepthBytes = depth;
            lblCur.setText(String.format("SP:    %s", Binary.intToHexString(sp)));
            lblInit.setText(String.format("Init:  %s", Binary.intToHexString(initialSp)));
            lblDepth.setText(String.format("Used:  %d B", Math.max(0, depth)));
            lblMax.setText(String.format("Max:   %d B", maxDepthBytes));
            repaint();
        }

        void reset() {
            spSamples.clear();
            initialSp = Integer.MIN_VALUE;
            maxDepthBytes = 0;
            lblCur.setText("SP:    --"); lblInit.setText("Init:  --");
            lblDepth.setText("Used:  0 B"); lblMax.setText("Max:   0 B");
            repaint();
        }

        /** Static — no bridge-accessor issues; can read package-visible fields directly. */
        private static void drawGraph(Graphics g, StackDepthPanel m, int w, int h) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int padL = 10, padR = 10, padT = 18, padB = 28;
                int plotW = w - padL - padR;
                int plotH = h - padT - padB;
                if (plotW <= 0 || plotH <= 0) return;

                // Grid lines
                g2.setColor(new Color(38, 46, 66));
                for (int i = 1; i < 5; i++) {
                    int gy = padT + plotH * i / 5;
                    g2.drawLine(padL, gy, w - padR, gy);
                }

                if (m.spSamples.isEmpty()) {
                    g2.setColor(new Color(80, 90, 110));
                    g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
                    String hint = "No $sp data yet — connect and run a program.";
                    int sw = g2.getFontMetrics().stringWidth(hint);
                    g2.drawString(hint, Math.max(0, (w - sw) / 2), h / 2);
                    return;
                }

                Integer[] arr = m.spSamples.toArray(new Integer[0]);
                int n = arr.length;

                long minSp = arr[0], maxSp = arr[0];
                for (int v : arr) { if (v < minSp) minSp = v; if (v > maxSp) maxSp = v; }
                long range = maxSp - minSp;
                if (range == 0) range = 4;
                long hiY      = maxSp + range / 8 + 1;
                long loY      = minSp - range / 8;
                long totalRange = hiY - loY;
                if (totalRange <= 0) totalRange = 1;

                float step = (float) plotW / Math.max(n - 1, 1);
                g2.setStroke(new BasicStroke(2f));

                for (int i = 1; i < n; i++) {
                    int x1 = padL + (int)((i - 1) * step);
                    int x2 = padL + (int)(i * step);
                    int y1 = padT + (int)((hiY - arr[i - 1]) * plotH / totalRange);
                    int y2 = padT + (int)((hiY - arr[i])     * plotH / totalRange);
                    // Clamp colour fraction to [0,1] to avoid Color IllegalArgumentException
                    float t = Math.max(0f, Math.min(1f,
                            (float)(maxSp - arr[i]) / (float)(range)));
                    int red   = Math.min(255, Math.max(0, (int)(60  + 195 * t)));
                    int green = Math.min(255, Math.max(0, (int)(200 - 100 * t)));
                    g2.setColor(new Color(red, green, 255));
                    g2.drawLine(x1, y1, x2, y2);
                }

                // Initial $sp baseline (dashed amber)
                if (m.initialSp != Integer.MIN_VALUE) {
                    int iy = padT + (int)((hiY - m.initialSp) * plotH / totalRange);
                    g2.setColor(new Color(255, 200, 60, 110));
                    g2.setStroke(new BasicStroke(1f, BasicStroke.CAP_BUTT,
                            BasicStroke.JOIN_MITER, 1f, new float[]{5, 4}, 0f));
                    g2.drawLine(padL, iy, w - padR, iy);
                    g2.setStroke(new BasicStroke(1f));
                    g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
                    g2.setColor(new Color(255, 200, 60));
                    g2.drawString("initial $sp", padL + 2, iy - 2);
                }

                // Current-sample dot
                int lastX = padL + (int)((n - 1) * step);
                int lastY = padT + (int)((hiY - arr[n - 1]) * plotH / totalRange);
                g2.setStroke(new BasicStroke(1f));
                g2.setColor(new Color(255, 255, 100));
                g2.fillOval(lastX - 4, lastY - 4, 8, 8);

                // Axis labels
                g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 8));
                g2.setColor(new Color(120, 140, 180));
                g2.drawString(String.format("%08X", (int) maxSp), padL, padT + 10);
                g2.drawString(String.format("%08X", (int) minSp), padL, h - padB + 4);
                g2.setColor(new Color(100, 130, 170));
                g2.drawString("shallow", w - padR - 50, padT + 10);
                g2.drawString("deep",    w - padR - 24, h - padB + 4);
            } finally {
                g2.dispose();
            }
        }
    }

    // =========================================================================
    // CPU Activity Gauge — radial speedometer of instruction execution rate
    // =========================================================================
    private static final class CpuGaugePanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int HISTORY  = 60; // 30s at 2 samples/s

        // Updated from simulation thread (tick) — read on EDT (sample)
        private volatile int ticksThisWindow = 0;

        // EDT-only fields
        private int  currentRate = 0;
        private int  peakRate    = 0;
        private long totalRate   = 0;
        private int  sampleCount = 0;
        private final java.util.ArrayDeque<Integer> rateHistory = new java.util.ArrayDeque<>();

        private Timer samplingTimer;

        CpuGaugePanel() {
            setBackground(new Color(10, 12, 20));
            setBorder(BorderFactory.createTitledBorder(
                "CPU Activity — instructions / second (PC-write rate)"));
            samplingTimer = new Timer(500, e -> sample());
            samplingTimer.start();
        }

        /** Called from simulation thread on every PC write. */
        void tick() { ticksThisWindow++; }

        /** Called on EDT every 500 ms. */
        private void sample() {
            int ticks = ticksThisWindow;
            ticksThisWindow = 0;
            currentRate = ticks * 2;   // 500 ms window → x2 = per second
            if (currentRate > peakRate) peakRate = currentRate;
            totalRate += currentRate;
            sampleCount++;
            rateHistory.addLast(currentRate);
            if (rateHistory.size() > HISTORY) rateHistory.pollFirst();
            repaint();
        }

        void stopTimer() {
            if (samplingTimer != null) { samplingTimer.stop(); samplingTimer = null; }
        }

        void reset() {
            ticksThisWindow = 0; currentRate = 0; peakRate = 0;
            totalRate = 0; sampleCount = 0; rateHistory.clear();
            repaint();
        }

        // ── helper: colour along arc (blue→cyan→green→yellow→red) ──────────
        private static Color arcColor(double t) {
            t = Math.max(0, Math.min(1, t));
            if (t < 0.33) {
                int g = (int)(100 + 155 * t / 0.33);
                return new Color(0, Math.min(255, g), 255);
            } else if (t < 0.66) {
                double s = (t - 0.33) / 0.33;
                return new Color((int)(255 * s), 255, (int)(255 * (1 - s)));
            } else {
                double s = (t - 0.66) / 0.34;
                return new Color(255, (int)(255 * (1 - s)), 0);
            }
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING,  RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING,     RenderingHints.VALUE_RENDER_QUALITY);

                int w = getWidth(), h = getHeight();
                int cx = w / 2, cy = (int)(h * 0.52);
                int r  = (int)(Math.min(w, h) * 0.36);
                if (r < 20) return;

                // ── radial background glow ────────────────────────────────
                java.awt.RadialGradientPaint bgGrad = new java.awt.RadialGradientPaint(
                    cx, cy, r * 1.3f,
                    new float[]{0f, 1f},
                    new Color[]{new Color(22, 30, 50), new Color(8, 10, 18)});
                g2.setPaint(bgGrad);
                g2.fillRect(0, 0, w, h);

                // Speedometer arc: 225° (7-o'clock) → clockwise 270° → -45° (5-o'clock)
                double startDeg = 225.0, sweepDeg = -270.0;
                int STEPS = 120;

                // ── dim rainbow track ─────────────────────────────────────
                g2.setStroke(new BasicStroke(14f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                for (int i = 0; i < STEPS; i++) {
                    double a0 = Math.toRadians(startDeg + sweepDeg * i       / STEPS);
                    double a1 = Math.toRadians(startDeg + sweepDeg * (i + 1) / STEPS);
                    Color c = arcColor((double) i / STEPS);
                    g2.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), 55));
                    g2.drawLine(cx + (int)((r + 6) * Math.cos(a0)),
                                cy - (int)((r + 6) * Math.sin(a0)),
                                cx + (int)((r + 6) * Math.cos(a1)),
                                cy - (int)((r + 6) * Math.sin(a1)));
                }

                // ── lit active arc ────────────────────────────────────────
                int maxRate = Math.max(peakRate, 100);
                double fraction = Math.min(1.0, (double) currentRate / maxRate);
                int activeSteps = (int)(fraction * STEPS);
                g2.setStroke(new BasicStroke(10f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                for (int i = 0; i < activeSteps; i++) {
                    double a0 = Math.toRadians(startDeg + sweepDeg * i       / STEPS);
                    double a1 = Math.toRadians(startDeg + sweepDeg * (i + 1) / STEPS);
                    Color c = arcColor((double) i / STEPS);
                    g2.setColor(c);
                    g2.drawLine(cx + (int)((r + 6) * Math.cos(a0)),
                                cy - (int)((r + 6) * Math.sin(a0)),
                                cx + (int)((r + 6) * Math.cos(a1)),
                                cy - (int)((r + 6) * Math.sin(a1)));
                }

                // ── tick marks ────────────────────────────────────────────
                for (int i = 0; i <= 20; i++) {
                    double t = (double) i / 20;
                    double a = Math.toRadians(startDeg + sweepDeg * t);
                    boolean major = (i % 4 == 0);
                    int r1 = major ? r - 16 : r - 9;
                    g2.setColor(major ? new Color(200, 215, 240) : new Color(90, 100, 130));
                    g2.setStroke(new BasicStroke(major ? 2f : 1f));
                    g2.drawLine(cx + (int)(r1 * Math.cos(a)), cy - (int)(r1 * Math.sin(a)),
                                cx + (int)(r  * Math.cos(a)), cy - (int)(r  * Math.sin(a)));
                    if (major) {
                        g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
                        g2.setColor(new Color(130, 150, 190));
                        String lbl = (i == 0) ? "0" : (i == 20) ? "MAX"
                                   : (int)(maxRate * t) + "";
                        int lx = cx + (int)((r - 30) * Math.cos(a));
                        int ly = cy - (int)((r - 30) * Math.sin(a));
                        int sw = g2.getFontMetrics().stringWidth(lbl);
                        g2.drawString(lbl, lx - sw / 2, ly + 4);
                    }
                }

                // ── needle (3-pass glow) ──────────────────────────────────
                double needleA = Math.toRadians(startDeg + sweepDeg * fraction);
                int nr = (int)(r * 0.82);
                Color nc = arcColor(fraction);
                float[] gw  = {9f, 5f, 2f};
                int[]   ga  = {25, 70, 230};
                for (int gi = 0; gi < 3; gi++) {
                    g2.setColor(new Color(nc.getRed(), nc.getGreen(), nc.getBlue(), ga[gi]));
                    g2.setStroke(new BasicStroke(gw[gi], BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g2.drawLine(cx, cy,
                        cx + (int)(nr * Math.cos(needleA)),
                        cy - (int)(nr * Math.sin(needleA)));
                }
                // small tail
                g2.setColor(new Color(160, 170, 200, 140));
                g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.drawLine(cx, cy,
                    cx - (int)(r * 0.14 * Math.cos(needleA)),
                    cy + (int)(r * 0.14 * Math.sin(needleA)));

                // ── centre hub ────────────────────────────────────────────
                int hubR = Math.max(6, (int)(r * 0.09));
                java.awt.RadialGradientPaint hub = new java.awt.RadialGradientPaint(
                    cx, cy, hubR,
                    new float[]{0f, 0.5f, 1f},
                    new Color[]{new Color(230, 240, 255), new Color(120, 140, 190), new Color(40, 50, 90)});
                g2.setPaint(hub);
                g2.fillOval(cx - hubR, cy - hubR, hubR * 2, hubR * 2);
                g2.setColor(new Color(180, 200, 240));
                g2.setStroke(new BasicStroke(1.5f));
                g2.drawOval(cx - hubR, cy - hubR, hubR * 2, hubR * 2);

                // ── digital readout ───────────────────────────────────────
                int textY = cy + r / 2 + 10;
                g2.setFont(new Font(Font.MONOSPACED, Font.BOLD, 30));
                g2.setColor(new Color(255, 255, 255));
                String rateStr = String.valueOf(currentRate);
                int rsw = g2.getFontMetrics().stringWidth(rateStr);
                g2.drawString(rateStr, cx - rsw / 2, textY);

                g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
                g2.setColor(new Color(140, 160, 210));
                String unit = "insn / sec";
                int usw = g2.getFontMetrics().stringWidth(unit);
                g2.drawString(unit, cx - usw / 2, textY + 15);

                int avg = sampleCount > 0 ? (int)(totalRate / sampleCount) : 0;
                g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
                g2.setColor(new Color(200, 100, 100));
                g2.drawString("Peak " + peakRate, cx - 40, textY + 30);
                g2.setColor(new Color(100, 200, 220));
                g2.drawString("Avg  " + avg,      cx + 10,  textY + 30);

                // ── history sparkline at bottom ───────────────────────────
                if (!rateHistory.isEmpty()) {
                    Integer[] hist = rateHistory.toArray(new Integer[0]);
                    int hn = hist.length;
                    int sY = h - 14, sH = 22, sX = 16, sW = w - 32;
                    int hmax = 1; for (int v : hist) if (v > hmax) hmax = v;
                    g2.setColor(new Color(30, 40, 60, 120));
                    g2.fillRoundRect(sX, sY - sH, sW, sH, 4, 4);
                    g2.setStroke(new BasicStroke(1.5f));
                    for (int i = 1; i < hn; i++) {
                        int x1 = sX + (int)((i - 1) * (float) sW / (HISTORY - 1));
                        int x2 = sX + (int)(i       * (float) sW / (HISTORY - 1));
                        int y1 = sY - (int)((float) hist[i - 1] / hmax * (sH - 2));
                        int y2 = sY - (int)((float) hist[i]     / hmax * (sH - 2));
                        g2.setColor(arcColor((double) hist[i] / hmax));
                        g2.drawLine(x1, y1, x2, y2);
                    }
                    // latest dot
                    int ldx = sX + (int)((hn - 1) * (float) sW / (HISTORY - 1));
                    int ldy = sY - (int)((float) hist[hn - 1] / hmax * (sH - 2));
                    g2.setColor(Color.WHITE);
                    g2.fillOval(ldx - 2, ldy - 2, 4, 4);
                }
            } finally {
                g2.dispose();
            }
        }
    }

    // =========================================================================
    // Stack Contents Map — live view of words stored in the stack
    // =========================================================================
    private static final class StackMapPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int ROWS  = 20; // words shown
        private static final int BELOW = 2;  // rows below $sp (unallocated region)

        private int currentSp = 0;
        private final int[]     addrs      = new int[ROWS];
        private final int[]     values     = new int[ROWS];
        private final boolean[] valid      = new boolean[ROWS];
        private final boolean[] changed    = new boolean[ROWS];
        private final int[]     prevValues = new int[ROWS];
        private final boolean[] prevValid  = new boolean[ROWS];

        StackMapPanel() {
            setBorder(BorderFactory.createTitledBorder(
                "Stack contents — words around $sp (amber row = current top of stack)"));
            setBackground(new Color(16, 20, 30));
            java.util.Arrays.fill(prevValues, Integer.MIN_VALUE);
        }

        /** Called from refreshGui() on the EDT. */
        void refresh(int sp) {
            if (sp == 0) return;
            currentSp = sp;
            int base = sp - BELOW * 4; // start a few words below $sp
            for (int i = 0; i < ROWS; i++) {
                int addr = base + i * 4;
                addrs[i] = addr;
                try {
                    int val = Memory.getInstance().getWord(addr);
                    changed[i]     = prevValid[i] && (val != prevValues[i]);
                    prevValues[i]  = val;
                    prevValid[i]   = true;
                    valid[i]       = true;
                    values[i]      = val;
                } catch (Exception e) {
                    valid[i] = false; prevValid[i] = false; changed[i] = false;
                }
            }
            repaint();
        }

        void reset() {
            currentSp = 0;
            java.util.Arrays.fill(prevValues, Integer.MIN_VALUE);
            java.util.Arrays.fill(prevValid,  false);
            java.util.Arrays.fill(valid,      false);
            java.util.Arrays.fill(changed,    false);
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            int pad = 8;
            int rowH = Math.max(14, (h - pad * 2 - 20) / ROWS);

            // Column X positions
            int xAddr  = pad;
            int xArrow = pad + 108;
            int xHex   = pad + 164;
            int xDec   = pad + 268;
            int xNote  = pad + 346;

            // Header
            g2.setFont(new Font(Font.MONOSPACED, Font.BOLD, 10));
            g2.setColor(new Color(140, 160, 200));
            g2.drawString("Address",    xAddr,  pad + 12);
            g2.drawString("Tag",        xArrow, pad + 12);
            g2.drawString("Hex",        xHex,   pad + 12);
            g2.drawString("Decimal",    xDec,   pad + 12);
            g2.drawString("Note",       xNote,  pad + 12);
            g2.setColor(new Color(50, 60, 80));
            g2.drawLine(pad, pad + 15, w - pad, pad + 15);

            if (currentSp == 0) {
                g2.setColor(new Color(80, 90, 110));
                g2.setFont(g2.getFont().deriveFont(11f));
                String hint = "Connect and run a MIPS program to see stack contents.";
                int sw = g2.getFontMetrics().stringWidth(hint);
                g2.drawString(hint, Math.max(0, (w - sw) / 2), h / 2);
                g2.dispose(); return;
            }

            for (int i = 0; i < ROWS; i++) {
                int y = pad + 18 + (ROWS - 1 - i) * rowH + rowH - 2; // bottom-to-top layout
                boolean isSp    = (addrs[i] == currentSp);
                boolean isBelow = (i < BELOW);

                // Row background
                Color rowBg = isBelow ? new Color(28, 26, 38)
                            : isSp    ? new Color(65, 52, 8)
                            : changed[i] ? new Color(30, 55, 20)
                            :              null;
                if (rowBg != null) {
                    g2.setColor(rowBg);
                    g2.fillRect(pad - 2, y - rowH + 3, w - pad * 2, rowH);
                }

                // Address column
                g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
                g2.setColor(isBelow ? new Color(70, 70, 100) : new Color(155, 175, 215));
                g2.drawString(Binary.intToHexString(addrs[i]), xAddr, y);

                // Tag column
                if (isSp) {
                    g2.setFont(new Font(Font.MONOSPACED, Font.BOLD, 10));
                    g2.setColor(new Color(255, 200, 60));
                    g2.drawString("<<$sp", xArrow, y);
                } else if (isBelow) {
                    g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
                    g2.setColor(new Color(70, 70, 100));
                    g2.drawString("below", xArrow, y);
                }

                // Value columns
                if (valid[i]) {
                    Color vc = changed[i] ? new Color(100, 255, 100)
                             : isSp       ? new Color(255, 215, 90)
                             : isBelow    ? new Color(60,  60,  90)
                             :              new Color(190, 210, 250);
                    g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
                    g2.setColor(vc);
                    g2.drawString(Binary.intToHexString(values[i]), xHex,  y);
                    g2.drawString(String.valueOf(values[i]),         xDec,  y);
                    if (changed[i]) {
                        g2.setFont(new Font(Font.MONOSPACED, Font.BOLD, 9));
                        g2.setColor(new Color(255, 90, 90));
                        g2.drawString("CHG", xNote, y);
                    }
                } else {
                    g2.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 10));
                    g2.setColor(new Color(55, 55, 75));
                    g2.drawString("(uninitialized)", xHex, y);
                }
            }

            // Stack-growth arrow on right margin
            int ax = w - 14;
            g2.setColor(new Color(80, 100, 140));
            g2.setStroke(new BasicStroke(1.5f));
            g2.drawLine(ax, pad + 20, ax, h - pad - 8);
            int[] apx = {ax - 5, ax + 5, ax};
            int[] apy = {h - pad - 14, h - pad - 14, h - pad - 4};
            g2.fillPolygon(apx, apy, 3);
            g2.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 8));
            g2.setColor(new Color(80, 100, 140));
            g2.drawString("grow", ax - 16, pad + 18);

            g2.dispose();
        }
    }

    // =========================================================================
    // Memory Access Heatmap — shows which memory regions are accessed most
    // =========================================================================
    private static final class MemHeatmapPanel extends JPanel {
        private static final long serialVersionUID = 1L;
        private static final int BUCKETS = 400;

        private final int[] readCounts  = new int[BUCKETS];
        private final int[] writeCounts = new int[BUCKETS];
        private volatile int totalAccesses = 0;
        private volatile int mode = 2; // 0=reads, 1=writes, 2=combined

        // Same visual-fraction segment layout as MemMapPanel
        private static final long[]   SEG_LO = {0x00000000L,0x00400000L,0x10000000L,0x7ff00000L,0x80000000L};
        private static final long[]   SEG_HI = {0x003fffffL,0x0fffffffL,0x7ffffffeL,0x7fffffffL,0xffffffffL};
        private static final double[] SEG_VF = {0.12, 0.20, 0.20, 0.18, 0.30};

        private final JLabel lblTotal = new JLabel("Accesses: 0");

        MemHeatmapPanel() {
            setLayout(new BorderLayout(4, 4));
            setBorder(BorderFactory.createTitledBorder(
                "Memory access heatmap (cold=dark, hot=red) — updates every 100 accesses"));
            setBackground(new Color(14, 16, 24));

            JPanel ctrl = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
            ctrl.setBackground(new Color(22, 24, 36));
            JButton btnR = new JButton("Reads");
            JButton btnW = new JButton("Writes");
            JButton btnB = new JButton("Both");
            JButton btnX = new JButton("Reset");
            btnR.addActionListener(e -> { mode = 0; repaint(); });
            btnW.addActionListener(e -> { mode = 1; repaint(); });
            btnB.addActionListener(e -> { mode = 2; repaint(); });
            btnX.addActionListener(e -> reset());
            lblTotal.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            lblTotal.setForeground(new Color(160, 180, 220));
            ctrl.add(new JLabel("Show:"));
            ctrl.add(btnR); ctrl.add(btnW); ctrl.add(btnB);
            ctrl.add(Box.createHorizontalStrut(10)); ctrl.add(btnX);
            ctrl.add(Box.createHorizontalStrut(10)); ctrl.add(lblTotal);
            add(ctrl, BorderLayout.NORTH);
            add(new HeatCanvas(), BorderLayout.CENTER);
        }

        private int addrToBucket(int addr) {
            long a = Integer.toUnsignedLong(addr);
            double frac = 0.0;
            for (int s = 0; s < SEG_LO.length; s++) {
                if (a <= SEG_HI[s]) {
                    double within = (double)(a - SEG_LO[s]) / Math.max(1L, SEG_HI[s] - SEG_LO[s] + 1L);
                    frac += within * SEG_VF[s];
                    break;
                }
                frac += SEG_VF[s];
            }
            return Math.min((int)(frac * BUCKETS), BUCKETS - 1);
        }

        /** Called from the simulation thread — must be fast. */
        void record(int addr, boolean isWrite) {
            int b = addrToBucket(addr);
            if (isWrite) writeCounts[b]++; else readCounts[b]++;
            int n = ++totalAccesses;
            if (n % 100 == 0) {
                repaint();
                SwingUtilities.invokeLater(() -> lblTotal.setText("Accesses: " + n));
            }
        }

        void reset() {
            java.util.Arrays.fill(readCounts,  0);
            java.util.Arrays.fill(writeCounts, 0);
            totalAccesses = 0;
            lblTotal.setText("Accesses: 0");
            repaint();
        }

        /** Heat colour: t in [0,1] → dark → blue → green → yellow → red. */
        private static Color heatColor(double t) {
            if (t <= 0)   return new Color(20, 20, 32);
            if (t < 0.25) return new Color(0, (int)(t * 4 * 160), (int)(t * 4 * 255));
            if (t < 0.50) return new Color(0, (int)(160 + (t - 0.25) * 4 * 80), 255);
            if (t < 0.75) return new Color((int)((t - 0.5) * 4 * 255), 220, (int)(255 - (t - 0.5) * 4 * 255));
            return new Color(255, (int)((1.0 - t) * 4 * 220), 0);
        }

        private class HeatCanvas extends JPanel {
            HeatCanvas() { setBackground(new Color(14, 16, 24)); }

            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                Graphics2D g2 = (Graphics2D) g.create();
                int w = getWidth(), h = getHeight();
                int padL = 10, padR = 10, padT = 10, padB = 44;
                int barH = Math.max(20, h - padT - padB - 16);
                int barW = w - padL - padR;

                int maxCount = 1;
                for (int b = 0; b < BUCKETS; b++) {
                    int c = mode == 0 ? readCounts[b]
                          : mode == 1 ? writeCounts[b]
                          : readCounts[b] + writeCounts[b];
                    if (c > maxCount) maxCount = c;
                }

                // Draw per-bucket heat bars
                float bw = (float) barW / BUCKETS;
                for (int b = 0; b < BUCKETS; b++) {
                    int c = mode == 0 ? readCounts[b]
                          : mode == 1 ? writeCounts[b]
                          : readCounts[b] + writeCounts[b];
                    double t = Math.log1p(c) / Math.log1p(maxCount);
                    g2.setColor(heatColor(t));
                    int bx = padL + (int)(b * bw);
                    int bwi = Math.max(1, (int)((b + 1) * bw) - (int)(b * bw));
                    g2.fillRect(bx, padT, bwi, barH);
                }

                // Segment boundary lines + labels
                String[] segNames  = {"Reserved",".text",".data","Stack","Kernel"};
                Color[]  segColors = {new Color(130,130,150), new Color(100,180,255),
                                      new Color(100,220,120), new Color(240,170,60),
                                      new Color(220,80,80)};
                double cumFrac = 0;
                for (int s = 0; s < SEG_LO.length; s++) {
                    int sx = padL + (int)(cumFrac * barW);
                    g2.setColor(new Color(255, 255, 255, 50));
                    g2.drawLine(sx, padT, sx, padT + barH);
                    g2.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 9));
                    g2.setColor(segColors[s]);
                    g2.drawString(segNames[s], sx + 2, padT + barH + 12);
                    cumFrac += SEG_VF[s];
                }

                // Border
                g2.setColor(new Color(80, 90, 120));
                g2.setStroke(new BasicStroke(1f));
                g2.drawRect(padL, padT, barW, barH);

                // Colour legend strip
                int legY = padT + barH + 18;
                for (int px = 0; px < barW; px++) {
                    g2.setColor(heatColor((double) px / barW));
                    g2.fillRect(padL + px, legY, 1, 10);
                }
                g2.setColor(new Color(120, 130, 160));
                g2.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 8));
                g2.drawString("cold (0)", padL, legY + 20);
                String ht = "hot (max)";
                g2.drawString(ht, padL + barW - g2.getFontMetrics().stringWidth(ht), legY + 20);

                if (totalAccesses == 0) {
                    g2.setColor(new Color(80, 90, 110));
                    g2.setFont(g2.getFont().deriveFont(12f));
                    String hint = "No accesses yet — connect and run a program.";
                    int sw = g2.getFontMetrics().stringWidth(hint);
                    g2.drawString(hint, Math.max(0, (w - sw) / 2), padT + barH / 2 + 5);
                }
                g2.dispose();
            }
        }
    }

    private static final class PipelineBanner extends JPanel {
        private static final long serialVersionUID = 1L;
        private int squashCursor = -1;
        private boolean returnGlow;

        PipelineBanner() {
            setPreferredSize(new Dimension(360, 160));
            setBorder(BorderFactory.createTitledBorder("Illustrative pipeline flush"));
        }

        void resetVisual() {
            squashCursor = -1;
            returnGlow = false;
            repaint();
        }

        void armSquashWave() {
            squashCursor = 0;
            returnGlow = false;
            repaint();
        }

        void markReturnWave() {
            squashCursor = -1;
            returnGlow = true;
            repaint();
        }

        void tick() {
            if (squashCursor >= 0 && squashCursor < 5) {
                squashCursor++;
                if (squashCursor >= 5) {
                    squashCursor = -1;
                }
                repaint();
            } else if (returnGlow) {
                returnGlow = false;
                repaint();
            }
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            String[] labels = {"IF", "ID", "EX", "MEM", "WB"};
            int usable = Math.max(getWidth() - 24, 60);
            int chip = usable / labels.length;
            int x = 12;
            int mid = Math.max(getHeight() / 2, 40);
            for (int i = 0; i < labels.length; i++) {
                boolean bubble = squashCursor >= 0 && i <= squashCursor;
                Color top = bubble ? new Color(255, 190, 190) : new Color(210, 210, 210);
                Color bottom = bubble ? new Color(220, 120, 120) : new Color(160, 160, 160);
                GradientPaint gp = new GradientPaint(x, mid - 28, top, x, mid + 28, bottom);
                g2.setPaint(gp);
                g2.fillRoundRect(x + 2, mid - 32, chip - 8, 64, 10, 10);
                g2.setColor(Color.DARK_GRAY);
                g2.drawRoundRect(x + 2, mid - 32, chip - 8, 64, 10, 10);
                g2.setColor(Color.WHITE);
                g2.setFont(g2.getFont().deriveFont(Font.BOLD, 14f));
                String tag = bubble ? "NOP" : labels[i];
                int sw = g2.getFontMetrics().stringWidth(tag);
                g2.drawString(tag, x + (chip - sw) / 2, mid + 5);
                x += chip;
            }
            if (returnGlow) {
                g2.setColor(new Color(0, 120, 120, 120));
                g2.fillRoundRect(10, getHeight() - 36, getWidth() - 20, 26, 8, 8);
            }
            g2.setColor(Color.DARK_GRAY);
            g2.setFont(g2.getFont().deriveFont(Font.PLAIN, 11f));
            String caption = squashCursor >= 0
                    ? "Red wave = conceptual squash while vector refill happens."
                    : "Idle until a trap refreshes bubbles.";
            int tw = g2.getFontMetrics().stringWidth(caption);
            g2.drawString(caption, Math.max((getWidth() - tw) / 2, 12), getHeight() - 12);
            g2.dispose();
        }
    }
}
