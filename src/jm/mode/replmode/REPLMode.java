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

import java.io.File;

import processing.app.Base;
import processing.app.Mode;
import processing.app.Platform;
import processing.app.RunnerListener;
import processing.app.Sketch;
import processing.app.SketchException;
import processing.app.ui.Editor;
import processing.app.ui.EditorException;
import processing.app.ui.EditorState;
import processing.mode.java.JavaBuild;
import processing.mode.java.JavaMode;
import processing.mode.java.runner.Runner;

/**
 * REPL Mode for Processing.
 * 
 */
public class REPLMode extends JavaMode {

  /**
   * Folder where REPL Mode's reference is stored
   */
  protected File replReference;

  /**
   * Describes whether an REPLEditor has already been shown. Used, for example,
   * to display the welcome screen once (and only once).
   */
  public static boolean firstEditorShown;
  
  public REPLMode(Base base, File folder) {
    super(base, folder);      
    
    /*
     * Do this to use the JavaMode's examples, libraries and reference, since
     * all of them are perfectly applicable to the REPL Mode
     */
    File javamodeFolder = Platform.getContentFile("modes/java");
    examplesFolder = new File(javamodeFolder, "examples");
    librariesFolder = new File(javamodeFolder, "libraries");
    referenceFolder = new File(javamodeFolder, "reference");
    
    replReference = new File(folder, "reference");
    
    firstEditorShown = false;
  }

  /**
   * Return the pretty/printable/menu name for this mode. This is separate from
   * the single word name of the folder that contains this mode. It could even
   * have spaces, though that might result in sheer madness or total mayhem.
   */
  @Override
  public String getTitle() {
    return "REPL Mode";
  }

  /**
   * Create a new editor associated with this mode.
   * @throws EditorException 
   */
  @Override
  public Editor createEditor(Base base, String path, EditorState state) throws EditorException {
    /*
     * Teensy little hack to show the welcome screen when the first time an
     * Editor is created, but not after that. Required since an REPLMode object
     * is created right at startup time (even if another mode is the active
     * one), and this method is called each time a new window is opened.
     */
    if (!firstEditorShown) {
      REPLWelcomeDialog.showWelcome();
      firstEditorShown = true;
    }
    return new REPLEditor(base, path, state, this);
  }

  /**
   * Returns the default extension for this editor setup.
   */
  /*
   * @Override public String getDefaultExtension() { return null; }
   */

  /**
   * Returns a String[] array of proper extensions.
   */
  @Override
  public String[] getExtensions() {
    // TODO: Is .repl even used anywhere?
    return new String[] { "pde", "java", "repl" };
  }

  /**
   * Get array of file/directory names that needn't be copied during "Save As".
   */
  /*
   * @Override public String[] getIgnorable() { return null; }
   */

  /**
   * Retrieve the ClassLoader for JavaMode. This is used by Compiler to load ECJ
   * classes. Thanks to Ben Fry.
   * 
   * @return the class loader from java mode
   */
  @Override
  public ClassLoader getClassLoader() {
    for (Mode m : base.getModeList()) {
      if (m.getClass().getName().equals(JavaMode.class.getName())) {
//				JavaMode jMode = (JavaMode) m;
        return m.getClassLoader();
      }
    }
    return null; // badness
  }
  
  /**
   * Handles the standard Java "Run" or "Present". Overridden to enable hot
   * swapping: the sketch is always built into the same pair of folders
   * (owned by the sketch's REPLEditor), and the editor keeps hold of the
   * runner so that saving the sketch can push the newly compiled classes
   * into the running VM.
   */
  @Override
  public Runner handleLaunch(Sketch sketch, RunnerListener listener,
                             final boolean present) throws SketchException {
    REPLEditor editor = findEditor(sketch);
    if (editor == null) {
      return super.handleLaunch(sketch, listener, present);
    }

    JavaBuild build = new JavaBuild(sketch);
    String appletClassName = build.build(editor.getMainSrcFolder(),
                                         editor.getMainBinFolder(), true);
    if (appletClassName != null) {
      final REPLRunner runtime = new REPLRunner(build, listener);
      runtime.snapshotClasses(editor.getMainBinFolder());
      editor.setMainRunner(runtime);
      new Thread(() -> {
        if (present) {
          runtime.present(null);
        } else {
          runtime.launch(null);
        }
      }, "REPL Mode sketch launcher").start();
      return runtime;
    }
    return null;
  }

  /**
   * @return The REPLEditor that has <code>sketch</code> open, or null
   */
  private REPLEditor findEditor(Sketch sketch) {
    for (Editor e : base.getEditors()) {
      if (e instanceof REPLEditor && e.getSketch() == sketch) {
        return (REPLEditor) e;
      }
    }
    return null;
  }

  /**
   * @return Returns the HTML file consisting of a guide for the REPL Mode 
   */
  public File getREPLReference() {
    return  new File(replReference, "REPLModeGuide.html");
  }
}