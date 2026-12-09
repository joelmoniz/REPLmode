/*
  An REPL/Live Coding Mode for Processing- https://github.com/joelmoniz/REPLmode
  
  A mode for Processing - http://processing.org
  Developed during Google Summer of Code 2015
  
  Copyright (c) 2015 Joel Moniz
  
  This program is free software; you can redistribute it and/or
  modify it under the terms of the GNU General Public License
  as published by the Free Software Foundation; either version 2
  of the License, or (at your option) any later version.
  
  This program is distributed in the hope that it will be useful,
  but WITHOUT ANY WARRANTY; without even the implied warranty of
  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
  GNU General Public License for more details.
  
  You should have received a copy of the GNU General Public License
  along with this program; if not, write to the Free Software
  Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, 
  USA.
 */
package jm.mode.replmode;

import java.awt.EventQueue;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.io.File;
import java.io.IOException;

import javax.swing.JMenu;
import javax.swing.JMenuItem;

import processing.app.Base;
import processing.app.Mode;
import processing.app.Platform;
import processing.app.Preferences;
import processing.app.RunnerListener;
import processing.app.Sketch;
import processing.app.SketchException;
import processing.app.Util;
import processing.app.ui.EditorException;
import processing.app.ui.EditorFooter;
import processing.app.ui.EditorState;
import processing.mode.java.JavaBuild;
import processing.mode.java.JavaEditor;

/**
 * Handles the editor window including tool bar and menu. Has
 * access to the Sketch. Primarily used to add in the REPL toggle
 * button and to display the REPL pane when the toggle button is 
 * pressed.
 */

public class REPLEditor extends JavaEditor {

  private static final long serialVersionUID = 5121439110477282724L;

  /**
   * REPL/Console Pane
   */
  protected REPLConsolePane replConsole;

  /**
   * Temporary dummy sketch used by the REPL Mode's Console to store, compile
   * and run the code typed in by the user 
   */
  protected Sketch replTempSketch;

  protected File untitledFolderLocation;

  /**
   * Runner of the REPL Console's sketch window
   */
  private volatile REPLRunner replRunner;

  /**
   * Runner of the main sketch (the one launched with the Run button), kept
   * so that saving can hot swap the changes into it
   */
  private volatile REPLRunner mainRunner;

  /**
   * The folder containing the intermediate .java files obtained by 
   * pre-processing the dummy .pde file created by the REPL Console
   */
  File replSrcFolder;

  /**
   * The folder containing the pre-processed .java (created by the REPL 
   * Console) files in their compiled .class form
   */
  File replBinFolder;

  /**
   * Build folders for the main sketch. The same folders are reused for each
   * run so the hot swapper can compare and push the compiled classes.
   */
  private File mainSrcFolder;
  private File mainBinFolder;

  REPLMode replMode;

  protected REPLEditor(Base base, String path, EditorState state, Mode mode)
      throws EditorException {
    super(base, path, state, mode);

    replMode = (REPLMode) mode;

    try {
      untitledFolderLocation = Util.createTempFolder("untitled", "repl", null);

      File subdir = new File(untitledFolderLocation, 
                             sanitizeName(sketch.getFolder().getName()));
      subdir.mkdirs();

      final File tempFile = new File(subdir, subdir.getName() + ".pde");
      tempFile.createNewFile();
      // Use the editor-less constructor so that this hidden sketch doesn't
      // get attached to (and confuse) this Editor
      replTempSketch = new Sketch(tempFile.getAbsolutePath(), mode);
      
      replSrcFolder = replTempSketch.makeTempFolder();
      replBinFolder = replTempSketch.makeTempFolder();
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  /**
   * The REPL sketch's main class is named after the folder, so make sure
   * the name is a valid Java identifier.
   */
  private static String sanitizeName(String name) {
    String clean = name.replaceAll("[^A-Za-z0-9_]", "_");
    if (clean.isEmpty() || !Character.isJavaIdentifierStart(clean.charAt(0))) {
      clean = "repl_" + clean;
    }
    return clean;
  }

  /**
   * Method to add a footer at the base of the editor with tabs to display the
   * Console, Errors pane and the REPL Console.
   */
  @Override
  public EditorFooter createFooter() {
    replConsole = new REPLConsolePane(this);

    EditorFooter footer = super.createFooter();
    footer.addPanel(replConsole, "REPL");

    replConsole.addComponentListener(new ComponentAdapter() {
      @Override
      public void componentShown(ComponentEvent e) {
        replConsole.requestFocus();
      }
    });

    return footer;
  }
  
  //---------------------------------------------------------------------------

  /**
   * Similar to prepareInitialRun() method, but with a few minor modifications
   * to suit the running of an REPL Sketch (such as no longer closing the 
   * window, not requiring to save, etc. 
   * @param replCode The code to be run
   */
  protected void prepareInitialREPLRun(String replCode) {
    // We no longer want the window to close
//    handleREPLStop();
//    internalCloseRunner();
    statusEmpty();

    // clear the console on each run, unless the user doesn't want to
    if (Preferences.getBoolean("console.auto_clear")) {
      console.clear();
    }

    replTempSketch.getCurrentCode().setProgram(replCode);
  }

  /**
   * Handles the running of the REPL Console's "dummy" sketch
   * @param code The code to be run
   * @param refresh Whether the updated code can simply be hot swapped in (if
   * false), or whether the sketch window needs to be closed and re-opened
   * (if true)
   */
  public void handleREPLRun(String code, boolean refresh) {
    new Thread(new Runnable() {
      public void run() {
        prepareInitialREPLRun(code);
        try {
          handleREPLLaunch(replTempSketch, REPLEditor.this, refresh);
        } catch (Exception e) {
          replConsole.getCommandPromptPane().handleException(e);
//          No longer needed, since window doesn't close
//          replConsole.getCommandPromptPane().runTempSketch(false, false);
        }
      }
    }).start();
  }

  /**
   * 
   * @return Returns the NavigationFilter associated with this 
   * REPLEditor's REPLConsolePane
   */
  public CommandPromptPane getCommandPromptPane() {
    return replConsole.getCommandPromptPane();
  }

  /**
   * Builds the REPL Console's sketch and either hot swaps it into the
   * running REPL window or (re)launches that window.
   */
  public REPLRunner handleREPLLaunch(Sketch sketch, RunnerListener listener,
                                     final boolean refresh) 
                                         throws SketchException {
    JavaBuild build = new JavaBuild(sketch);
    String appletClassName = build.build(replSrcFolder, replBinFolder, false);
    if (appletClassName == null) {
      return null;
    }

    REPLRunner current = replRunner;
    if (!refresh && current != null && current.isAlive()) {
      if (current.hotSwap(replBinFolder) == REPLRunner.HotSwapResult.SWAPPED) {
        return current;
      }
    }

    handleREPLStop();
    final REPLRunner runner = new REPLRunner(build, listener);
    runner.snapshotClasses(replBinFolder);
    replRunner = runner;
    new Thread(runner::launchREPL, "REPL Mode console sketch").start();
    return runner;
  }

  /**
   * Closes the REPL Console's sketch window, if open.
   */
  public void handleREPLStop() {
    REPLRunner runner = replRunner;
    replRunner = null;
    if (runner != null) {
      try {
        runner.close();
      } catch (Exception e) {
        statusError(e);
      }
    }
  }

  //---------------------------------------------------------------------------
  // Main sketch hot swapping

  File getMainSrcFolder() {
    if (mainSrcFolder == null) {
      mainSrcFolder = sketch.makeTempFolder();
    }
    return mainSrcFolder;
  }

  File getMainBinFolder() {
    if (mainBinFolder == null) {
      mainBinFolder = sketch.makeTempFolder();
    }
    return mainBinFolder;
  }

  void setMainRunner(REPLRunner runner) {
    mainRunner = runner;
  }

  /**
   * In addition to saving, recompiles the sketch and hot swaps the new code
   * into the running sketch window (if there is one). If the change can't be
   * hot swapped (a method or global variable was added or removed, say), the
   * sketch is restarted instead.
   */
  @Override
  public boolean handleSave(boolean immediately) {
    boolean res = super.handleSave(immediately);

    final REPLRunner runner = mainRunner;
    if (res && runner != null && runner.isAlive()) {
      new Thread(() -> hotSwapMainSketch(runner), "REPL Mode hot swap").start();
    }
    return res;
  }

  private void hotSwapMainSketch(REPLRunner runner) {
    try {
      JavaBuild build = new JavaBuild(sketch);
      if (build.build(getMainSrcFolder(), getMainBinFolder(), true) == null) {
        return;
      }
      switch (runner.hotSwap(getMainBinFolder())) {
        case SWAPPED:
          EventQueue.invokeLater(() -> statusNotice("Hot swapped."));
          break;
        case RESTART:
          EventQueue.invokeLater(() -> {
            statusNotice("The structure of the sketch changed " +
                         "(a method or global variable was added or removed)," +
                         " so REPL Mode restarted it.");
            handleRun();
          });
          break;
        case NOT_RUNNING:
          break;
      }
    } catch (SketchException e) {
      EventQueue.invokeLater(() -> statusError(e));
    }
  }

  /**
   * Now not only close the PDE's sketch window, but close the sketch window
   * associated with the REPL Mode's Console too
   */
  @Override
  public void internalCloseRunner() {
    super.internalCloseRunner();
    mainRunner = null;
    handleREPLStop();
  }

  //---------------------------------------------------------------------------
  
  /**
   * In addition to the normal Help menu options, add in a few extra options
   * for the REPL Mode too.
   */
  @Override
  public JMenu buildHelpMenu() {
    JMenu replHelpMenu = super.buildHelpMenu();
    JMenuItem item = null;
    
    replHelpMenu.addSeparator();
    
    item = new JMenuItem("REPL Mode");
    item.setEnabled(false);
    replHelpMenu.add(item);

    item = new JMenuItem("Getting started");
    item.addActionListener(new ActionListener() {
      public void actionPerformed(ActionEvent e) {
        REPLWelcomeDialog.showHelp();
      }
    });
    replHelpMenu.add(item);

    item = new JMenuItem("REPL Mode- A Guide");
    item.addActionListener(new ActionListener() {
      public void actionPerformed(ActionEvent e) {
        showReferenceFile(replMode.getREPLReference());
      }
    });
    replHelpMenu.add(item);

    item = new JMenuItem("Report a bug");
    item.addActionListener(new ActionListener() {
      public void actionPerformed(ActionEvent e) {
        Platform.openURL("https://github.com/aprilcoffee/REPLmode/issues/new");
      }
    });
    replHelpMenu.add(item);
    
    return replHelpMenu;
  }

}
