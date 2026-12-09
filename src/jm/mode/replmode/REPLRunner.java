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
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import processing.app.RunnerListener;
import processing.app.SketchException;
import processing.app.exec.StreamRedirectThread;
import processing.mode.java.JavaBuild;
import processing.mode.java.runner.MessageSiphon;
import processing.mode.java.runner.Runner;

import com.sun.jdi.Field;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.event.VMStartEvent;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;

/**
 * Runner used both for the REPL Console's sketch and for hot swapping the
 * main sketch.
 * <p>
 * Earlier versions of REPL Mode relied on an external java agent
 * (HotswapAgent + DCEVM) to reload classes. That stack does not work on the
 * stock JDK 17 that ships with Processing 4, so hot swapping is now done
 * directly through the JDI connection that Processing already opens to every
 * sketch VM, via {@link VirtualMachine#redefineClasses(Map)}. A standard JVM
 * supports redefining method bodies (which is all the REPL Console ever
 * changes: the body of <code>draw()</code>). Structural changes such as
 * adding a field or method are reported via {@link HotSwapResult#RESTART} so
 * that the caller can restart the sketch instead.
 */
public class REPLRunner extends Runner {

  /** Outcome of a call to {@link #hotSwap(File)} */
  public enum HotSwapResult {
    /** Classes were redefined (or nothing had changed) */
    SWAPPED,
    /** The change could not be hot swapped; the sketch must be restarted */
    RESTART,
    /** There is no live VM to swap into */
    NOT_RUNNING
  }

  /** How long to wait for a VM that is still launching before giving up */
  private static final long VM_WAIT_MILLIS = 10_000;

  /** Bytes of each class last loaded into (or swapped into) the sketch VM */
  private final Map<String, byte[]> loadedClassBytes = new HashMap<>();

  /** Set while the VM is being launched, cleared once it has exited */
  private volatile boolean launching;

  public REPLRunner(JavaBuild build, RunnerListener listener)
      throws SketchException {
    super(build, listener);
  }

  //---------------------------------------------------------------------------
  // REPL Console sketch

  /**
   * Launches the VM for the REPL Console's sketch and blocks until it exits.
   */
  public void launchREPL() {
    launching = true;
    try {
      if (launchVirtualMachine(false, null)) {
        generateREPLTrace();
      }
    } finally {
      launching = false;
    }
  }

  /**
   * Similar to {@link Runner#generateTrace()}, except that uncaught
   * exceptions are reported in the REPL Console instead of the status area,
   * and the editor's Run button state is left alone.
   */
  protected void generateREPLTrace() {
    // See Runner.generateTrace(): without this the exception request below
    // can fail with an ObjectCollectedException.
    vm.allThreads();

    EventRequestManager mgr = vm.eventRequestManager();
    // only the uncaught exceptions
    ExceptionRequest excReq = mgr.createExceptionRequest(null, false, true);
    excReq.setSuspendPolicy(EventRequest.SUSPEND_ALL);
    excReq.enable();

    Thread eventThread = new Thread(() -> {
      try {
        boolean connected = true;
        while (connected) {
          EventQueue eventQueue = vm.eventQueue();
          // remove() blocks until event(s) available
          EventSet eventSet = eventQueue.remove();

          for (Event event : eventSet) {
            if (event instanceof VMStartEvent) {
              vm.resume();
            } else if (event instanceof ExceptionEvent) {
              exceptionEvent((ExceptionEvent) event);
              if (listener instanceof REPLEditor) {
                REPLEditor replEditor = (REPLEditor) listener;
                String errMsg = replEditor.getStatusMessage();
                replEditor.statusEmpty();
                CommandPromptPane cmd = replEditor.getCommandPromptPane();
                if (errMsg != null && errMsg.contains("size_.html")) {
                  cmd.handleException("size() cannot be called from within" +
                      " the REPL Console. Please use init or resize instead.");
                } else {
                  cmd.handleException(errMsg);
                }
              }
              close();
              connected = false;
            } else if (event instanceof VMDisconnectEvent) {
              connected = false;
            }
          }
        }
      } catch (com.sun.jdi.VMDisconnectedException e) {
        // sketch window was closed; nothing to do
      } catch (Exception e) {
        System.err.println("REPL Mode: event thread crashed: " + e.getMessage());
        e.printStackTrace();
      }
    }, "REPL Mode JDI event thread");
    eventThread.start();

    errThread = new MessageSiphon(process.getErrorStream(), this).getThread();
    outThread = new StreamRedirectThread("JVM stdout Reader",
                                         process.getInputStream(), sketchOut);
    errThread.start();
    outThread.start();

    try {
      eventThread.join();
      errThread.join();
      outThread.join();
    } catch (InterruptedException exc) {
      Thread.currentThread().interrupt();
    }
  }

  //---------------------------------------------------------------------------
  // Hot swapping

  /**
   * @return true if the sketch VM is up (or is still being launched)
   */
  public boolean isAlive() {
    if (launching && vm == null) {
      return true;
    }
    return vm != null && process != null && process.isAlive();
  }

  /**
   * Remembers the bytes of the classes in <code>binFolder</code> as the ones
   * currently loaded in the sketch VM. Call this right before launching, so
   * that the next {@link #hotSwap(File)} only redefines what changed.
   */
  public void snapshotClasses(File binFolder) {
    loadedClassBytes.clear();
    loadedClassBytes.putAll(readClasses(binFolder));
  }

  /**
   * Redefines, in the running sketch VM, every class in
   * <code>binFolder</code> whose bytecode changed since the last launch or
   * swap.
   */
  public synchronized HotSwapResult hotSwap(File binFolder) {
    VirtualMachine machine = waitForVM();
    if (machine == null || !isAlive()) {
      return HotSwapResult.NOT_RUNNING;
    }
    if (!machine.canRedefineClasses()) {
      return HotSwapResult.RESTART;
    }

    Map<String, byte[]> current = readClasses(binFolder);
    Map<ReferenceType, byte[]> toRedefine = new HashMap<>();
    for (Map.Entry<String, byte[]> entry : current.entrySet()) {
      byte[] previous = loadedClassBytes.get(entry.getKey());
      if (previous != null && Arrays.equals(previous, entry.getValue())) {
        continue;
      }
      List<ReferenceType> types = machine.classesByName(entry.getKey());
      // Classes the VM hasn't loaded yet (new or not yet used) will be read
      // from the bin folder when they're first needed
      for (ReferenceType type : types) {
        toRedefine.put(type, entry.getValue());
      }
    }

    // A class that disappeared (e.g. an inner class was removed) can't be
    // undone without a restart
    for (String name : loadedClassBytes.keySet()) {
      if (!current.containsKey(name) &&
          !machine.classesByName(name).isEmpty()) {
        return HotSwapResult.RESTART;
      }
    }

    if (!toRedefine.isEmpty()) {
      try {
        machine.redefineClasses(toRedefine);
      } catch (UnsupportedOperationException |
               LinkageError e) {
        // e.g. a method or field was added/removed, or a signature changed
        return HotSwapResult.RESTART;
      } catch (com.sun.jdi.VMDisconnectedException e) {
        return HotSwapResult.NOT_RUNNING;
      }
    }
    loadedClassBytes.clear();
    loadedClassBytes.putAll(current);
    return HotSwapResult.SWAPPED;
  }

  /**
   * Waits for a VM that is still being launched to attach.
   */
  private VirtualMachine waitForVM() {
    long deadline = System.currentTimeMillis() + VM_WAIT_MILLIS;
    while (vm == null && launching && System.currentTimeMillis() < deadline) {
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    return vm;
  }

  /**
   * @return A map from binary class name to class file bytes, for every
   * <code>.class</code> file in <code>binFolder</code>
   */
  static Map<String, byte[]> readClasses(File binFolder) {
    Map<String, byte[]> classes = new HashMap<>();
    if (binFolder == null || !binFolder.isDirectory()) {
      return classes;
    }
    Path root = binFolder.toPath();
    try (Stream<Path> paths = Files.walk(root)) {
      List<Path> classFiles = paths
          .filter(p -> p.toString().endsWith(".class"))
          .collect(Collectors.toList());
      for (Path p : classFiles) {
        String rel = root.relativize(p).toString();
        String name = rel.substring(0, rel.length() - ".class".length())
            .replace(File.separatorChar, '.');
        classes.put(name, Files.readAllBytes(p));
      }
    } catch (IOException e) {
      e.printStackTrace();
    }
    return classes;
  }

  //---------------------------------------------------------------------------
  // Error handling

  /**
   * Overridden from Runner for the only reason that Java doesn't allow the
   * static method handleCommonErrors() to be overridden.
   */
  @Override
  public void exceptionEvent(ExceptionEvent event) {
    ObjectReference or = event.exception();
    ReferenceType rt = or.referenceType();
    String exceptionName = rt.name();
    Field messageField = rt.fieldByName("detailMessage");
    Value messageValue = messageField == null ? null : or.getValue(messageField);

    int last = exceptionName.lastIndexOf('.');
    String message = exceptionName.substring(last + 1);
    if (messageValue != null) {
      String messageStr = messageValue.toString();
      if (messageStr.startsWith("\"")) {
        messageStr = messageStr.substring(1, messageStr.length() - 1);
      }
      message += ": " + messageStr;
    }

    if (!handleCommonErrors(exceptionName, message, listener, sketchErr)) {
      reportException(message, or, event.thread());
    }
  }

  /**
   * Provide more useful explanations of common error messages.
   *
   * @return true if the error was purtified, false otherwise
   */
  public static boolean handleCommonErrors(final String exceptionClass,
                                           final String message,
                                           final RunnerListener listener,
                                           final PrintStream err) {
    return Runner.handleCommonErrors(exceptionClass, message, listener, err);
  }
}
