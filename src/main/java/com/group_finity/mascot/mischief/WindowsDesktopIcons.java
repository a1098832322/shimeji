package com.group_finity.mascot.mischief;

import com.alibaba.fastjson.JSONObject;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.BaseTSD.SIZE_T;
import com.sun.jna.platform.win32.COM.Unknown;
import com.sun.jna.platform.win32.Guid.CLSID;
import com.sun.jna.platform.win32.Guid.IID;
import com.sun.jna.platform.win32.Guid.REFIID;
import com.sun.jna.platform.win32.Ole32;
import com.sun.jna.platform.win32.User32;
import com.sun.jna.platform.win32.Variant.VARIANT;
import com.sun.jna.platform.win32.WinDef.HWND;
import com.sun.jna.platform.win32.WinDef.LPARAM;
import com.sun.jna.platform.win32.WinDef.LRESULT;
import com.sun.jna.platform.win32.WinDef.POINT;
import com.sun.jna.platform.win32.WinDef.RECT;
import com.sun.jna.platform.win32.WinDef.WPARAM;
import com.sun.jna.platform.win32.WinNT.HANDLE;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.ptr.PointerByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.W32APIOptions;
import java.awt.Point;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.function.IntPredicate;

/** Reads and eats desktop view items through Explorer's IFolderView and the desktop list view. */
final class WindowsDesktopIcons {
    static final String AUTO_ARRANGE = "desktopAutoArrange";
    private static final CLSID SHELL_WINDOWS = new CLSID("{9BA05972-F6A8-11CF-A442-00A0C90A8F39}");
    private static final IID IID_SHELL_WINDOWS = new IID("{85CB6900-4D95-11CF-960C-0080C7F4EE85}");
    private static final IID IID_SERVICE_PROVIDER = new IID("{6D5140C1-7436-11CE-8034-00AA006009FA}");
    private static final IID TOP_LEVEL_BROWSER = new IID("{4C96BE40-915C-11CF-99D3-00AA004AE837}");
    private static final IID IID_SHELL_BROWSER = new IID("{000214E2-0000-0000-C000-000000000046}");
    private static final IID IID_FOLDER_VIEW = new IID("{CDE725B0-CCC9-4519-917E-325D72FAB4CE}");
    private static final IID IID_FOLDER_VIEW_2 = new IID("{1AF3A467-214F-4298-908E-06B03E0B39F9}");
    private static final int FWF_AUTOARRANGE = 1;
    private static final int SWC_DESKTOP = 8;
    private static final int SWFO_NEEDDISPATCH = 1;
    private static final int SVGIO_ALLVIEW = 2;
    private static final int SVSI_POSITIONITEM = 0x80;
    // View-only list messages: removing a SysListView32 item hides the icon without touching its file.
    private static final int LVM_GETITEMCOUNT = 0x1004;
    private static final int LVM_DELETEITEM = 0x1008;
    private static final int LVM_GETITEMPOSITION = 0x1010;
    private static final int TARGET_REMOVED = 1;
    private static final int SMTO_NORMAL = 0x0000;
    private static final int MESSAGE_TIMEOUT_MS = 2000;
    // A full desktop refresh re-enumerates the folder and brings view-hidden icons back.
    private static final int SHCNE_ASSOCCHANGED = 0x08000000;
    private static final int SHCNF_IDLIST = 0x0000;
    private static final int PROCESS_QUERY_INFORMATION = 0x0400;
    private static final int PROCESS_VM_OPERATION = 0x0008;
    private static final int PROCESS_VM_READ = 0x0010;
    private static final int EXPLORER_ACCESS = PROCESS_QUERY_INFORMATION | PROCESS_VM_OPERATION | PROCESS_VM_READ;
    private static final int MEM_COMMIT = 0x1000;
    private static final int MEM_RELEASE = 0x8000;
    private static final int PAGE_READWRITE = 0x04;
    private static final int POINT_SIZE = 8;
    private static final int CLSCTX_ALL = 23;
    private static final int RPC_E_CHANGED_MODE = 0x80010106;
    private static final int MAX_ICON_DISTANCE = 160;

    interface ShellItems extends StdCallLibrary {
        ShellItems INSTANCE = Native.load("shell32", ShellItems.class);
        int ILGetSize(Pointer pidl);
    }

    interface DesktopCoordinates extends StdCallLibrary {
        DesktopCoordinates INSTANCE = Native.load("user32", DesktopCoordinates.class, W32APIOptions.DEFAULT_OPTIONS);
        boolean ClientToScreen(HWND window, POINT point);
        HWND WindowFromPoint(POINT.ByValue point);
    }

    interface ShellNotifications extends StdCallLibrary {
        ShellNotifications INSTANCE = Native.load("shell32", ShellNotifications.class, W32APIOptions.DEFAULT_OPTIONS);
        void SHChangeNotify(int eventId, int flags, Pointer item1, Pointer item2);
    }

    interface ListMessages extends StdCallLibrary {
        ListMessages INSTANCE = Native.load("user32", ListMessages.class, W32APIOptions.DEFAULT_OPTIONS);
        LRESULT SendMessageTimeout(HWND window, int message, WPARAM wParam, LPARAM lParam, int flags, int timeout, IntByReference result);
        int GetWindowThreadProcessId(HWND window, IntByReference processId);
    }

    /** Cross-process access so the desktop list can receive a pointer to a buffer inside Explorer. */
    interface CrossProcess extends StdCallLibrary {
        CrossProcess INSTANCE = Native.load("kernel32", CrossProcess.class, W32APIOptions.DEFAULT_OPTIONS);
        HANDLE OpenProcess(int access, boolean inherit, int processId);
        boolean CloseHandle(HANDLE handle);
        Pointer VirtualAllocEx(HANDLE process, Pointer address, SIZE_T size, int type, int protection);
        boolean VirtualFreeEx(HANDLE process, Pointer address, SIZE_T size, int type);
        boolean ReadProcessMemory(HANDLE process, Pointer address, Pointer buffer, SIZE_T size, IntByReference read);
        boolean IsWow64Process(HANDLE process, IntByReference wow64);
    }

    boolean supportsViewRemoval() {
        try (FolderView view = FolderView.open()) {
            return view != null && view.supportsViewRemoval();
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    Point move(Point anchor, RestoreJournal journal) throws IOException {
        try (FolderView view = FolderView.open()) {
            if (view == null || !User32.INSTANCE.IsWindowVisible(view.list)) return null;
            POINT origin = new POINT();
            POINT spacing = new POINT();
            RECT client = new RECT();
            if (!DesktopCoordinates.INSTANCE.ClientToScreen(view.list, origin) ||
                !User32.INSTANCE.GetClientRect(view.list, client) || !view.spacing(spacing)) return null;

            List<Icon> icons = view.icons();
            Icon closest = null;
            double distance = MAX_ICON_DISTANCE;
            for (Icon icon : icons) {
                POINT.ByValue center = new POINT.ByValue();
                center.x = origin.x + icon.position.x + spacing.x / 2;
                center.y = origin.y + icon.position.y + spacing.y / 3;
                double candidate = anchor.distance(center.x, center.y);
                if (candidate < distance && view.list.equals(DesktopCoordinates.INSTANCE.WindowFromPoint(center))) {
                    closest = icon;
                    distance = candidate;
                }
            }
            if (closest == null) return null;
            if (!view.hide(closest, journal)) return null;
            return new Point(origin.x + closest.position.x + spacing.x / 2,
                origin.y + closest.position.y + spacing.y / 3);
        }
    }

    boolean restoreHidden(JSONObject record) {
        String id = record.getJSONObject("identity").getString("pidl");
        if (id == null) return false;
        try (FolderView view = FolderView.open()) {
            if (Base64.getDecoder().decode(id).length == 0) return false;
            for (Icon icon : view.icons()) if (id.equals(icon.id)) return true;
            view.refreshDesktop();
            // The refresh re-enumerates asynchronously; poll briefly for the icon to reappear.
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                try { Thread.sleep(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
                for (Icon icon : view.icons()) if (id.equals(icon.id)) return true;
            }
            return false;
        } catch (IllegalArgumentException e) { return false; }
    }

    boolean restoreAutoArrange(JSONObject record) {
        if (!Boolean.TRUE.equals(record.getJSONObject("identity").get("enabled"))) return false;
        try (FolderView view = FolderView.open()) {
            return view != null && view.setAutoArrange(true);
        }
    }

    boolean restore(JSONObject record) {
        JSONObject identity = record.getJSONObject("identity");
        String pidl = identity.getString("pidl");
        if (pidl == null || !identity.containsKey("movedX") || !identity.containsKey("movedY")) return false;
        try (FolderView view = FolderView.open()) {
            if (view == null) return false;
            List<Icon> icons = view.icons();
            for (Icon icon : icons) {
                if (!pidl.equals(icon.id)) continue;
                Point moved = new Point(identity.getIntValue("movedX"), identity.getIntValue("movedY"));
                if (!moved.equals(icon.position)) return true;
                Point original = new Point(record.getIntValue("x"), record.getIntValue("y"));
                POINT spacing = new POINT();
                return view.canPosition() && view.spacing(spacing) &&
                    isVacant(original, icon, icons, spacing) && view.setPosition(icon, original) &&
                    original.equals(view.readPosition(icon));
            }
            // Explorer can populate icons after the desktop view becomes available.
            return false;
        }
    }

    private static boolean isVacant(Point position, Icon target, List<Icon> icons, POINT spacing) {
        for (Icon icon : icons) {
            if (icon != target && Math.abs(icon.position.x - position.x) < spacing.x &&
                Math.abs(icon.position.y - position.y) < spacing.y) return false;
        }
        return true;
    }

    private static final class Icon {
        final byte[] pidl;
        final String id;
        final Point position;

        Icon(byte[] pidl, Point position) {
            this.pidl = pidl;
            this.id = Base64.getEncoder().encodeToString(pidl);
            this.position = position;
        }
    }

    private static final class ComObject extends Unknown implements AutoCloseable {
        ComObject(Pointer pointer) {
            super(pointer);
        }

        int call(int slot, Object... parameters) {
            Object[] args = new Object[parameters.length + 1];
            args[0] = getPointer();
            System.arraycopy(parameters, 0, args, 1, parameters.length);
            return _invokeNativeInt(slot, args);
        }

        @Override public void close() {
            Release();
        }
    }

    private static final class FolderView implements AutoCloseable {
        private final ComObject folder;
        private final boolean uninitialize;
        private final HWND list;

        private FolderView(Pointer folder, HWND list, boolean uninitialize) {
            this.folder = new ComObject(folder);
            this.list = list;
            this.uninitialize = uninitialize;
        }

        static FolderView open() {
            int initialized = Ole32.INSTANCE.CoInitializeEx(null, Ole32.COINIT_APARTMENTTHREADED).intValue();
            if (initialized < 0 && initialized != RPC_E_CHANGED_MODE) return null;
            FolderView view = null;
            try {
                view = findDesktop(initialized >= 0);
                return view;
            } finally {
                if (view == null && initialized >= 0) Ole32.INSTANCE.CoUninitialize();
            }
        }

        private static FolderView findDesktop(boolean uninitialize) {
            PointerByReference result = new PointerByReference();
            if (Ole32.INSTANCE.CoCreateInstance(SHELL_WINDOWS, null, CLSCTX_ALL, IID_SHELL_WINDOWS, result).intValue() != 0)
                return null;
            try (ComObject windows = new ComObject(result.getValue())) {
                // IShellWindows::FindWindowSW
                if (windows.call(15, new VARIANT(0), new VARIANT(), SWC_DESKTOP,
                    new IntByReference(), SWFO_NEEDDISPATCH, result) != 0) return null;
                try (ComObject dispatch = new ComObject(result.getValue())) {
                    if (dispatch.QueryInterface(new REFIID(IID_SERVICE_PROVIDER), result).intValue() != 0) return null;
                    try (ComObject services = new ComObject(result.getValue())) {
                        // IServiceProvider::QueryService
                        if (services.call(3, TOP_LEVEL_BROWSER, IID_SHELL_BROWSER, result) != 0) return null;
                    }
                    try (ComObject browser = new ComObject(result.getValue())) {
                        // IShellBrowser::QueryActiveShellView
                        if (browser.call(15, result) != 0) return null;
                    }
                    try (ComObject shellView = new ComObject(result.getValue())) {
                        // IOleWindow::GetWindow
                        if (shellView.call(3, result) != 0) return null;
                        HWND list = User32.INSTANCE.FindWindowEx(new HWND(result.getValue()), null, "SysListView32", null);
                        if (list == null || shellView.QueryInterface(new REFIID(IID_FOLDER_VIEW), result).intValue() != 0)
                            return null;
                        return new FolderView(result.getValue(), list, uninitialize);
                    }
                }
            }
        }

        boolean canPosition() {
            // IFolderView::GetAutoArrange returns S_FALSE when auto-arrange is off.
            return autoArrangeState() == 1;
        }

        private int autoArrangeState() {
            return folder.call(14);
        }

        private boolean setAutoArrange(boolean enabled) {
            int current = autoArrangeState();
            int desired = enabled ? 0 : 1;
            if (current == desired) return true;
            if (current != 0 && current != 1) return false;

            PointerByReference result = new PointerByReference();
            if (folder.QueryInterface(new REFIID(IID_FOLDER_VIEW_2), result).intValue() != 0) return false;
            try (ComObject folderView2 = new ComObject(result.getValue())) {
                // IFolderView2::SetCurrentFolderFlags applies only the bits in the mask.
                folderView2.call(24, FWF_AUTOARRANGE, enabled ? FWF_AUTOARRANGE : 0);
                return autoArrangeState() == desired;
            }
        }

        boolean spacing(POINT spacing) {
            return folder.call(12, spacing) == 0 && spacing.x > 0 && spacing.y > 0;
        }

        List<Icon> icons() {
            IntByReference count = new IntByReference();
            List<Icon> icons = new ArrayList<>();
            if (folder.call(7, SVGIO_ALLVIEW, count) != 0) return icons;
            PointerByReference item = new PointerByReference();
            for (int index = 0; index < count.getValue(); index++) {
                // IFolderView::Item allocates the relative PIDL with the COM allocator.
                if (folder.call(6, index, item) != 0) continue;
                Pointer pidl = item.getValue();
                try {
                    Point position = readPosition(pidl);
                    if (position != null) icons.add(new Icon(pidl.getByteArray(0, ShellItems.INSTANCE.ILGetSize(pidl)), position));
                } finally {
                    Ole32.INSTANCE.CoTaskMemFree(pidl);
                }
            }
            return icons;
        }

        boolean hide(Icon icon, RestoreJournal journal) throws IOException {
            for (JSONObject record : journal.pending()) {
                if ("hiddenIcon".equals(record.getString("kind")) &&
                    icon.id.equals(record.getJSONObject("identity").getString("pidl"))) return false;
            }
            int index = indexOf(icon);
            // Confirm the list item really is this icon before anything is mutated.
            if (index < 0 || !positionsMatch(index, icon)) return false;
            JSONObject identity = new JSONObject();
            identity.put("pidl", icon.id);
            String id = journal.record("hiddenIcon", identity, icon.position.x, icon.position.y);
            if (!deleteViewItem(index)) {
                journal.discard(id);
                return false;
            }
            List<Icon> remaining = icons();
            // An empty or unchanged enumeration means the removal could not be verified.
            if (remaining.isEmpty() || remaining.stream().anyMatch(item -> icon.id.equals(item.id))) {
                journal.discard(id);
                return false;
            }
            return true;
        }

        /** Real eating needs Explorer to accept a cross-process list probe at our bitness. */
        private boolean supportsViewRemoval() {
            if (icons().isEmpty()) return false;
            return remotePosition(0) != null;
        }

        private int indexOf(Icon icon) {
            IntByReference count = new IntByReference();
            if (folder.call(7, SVGIO_ALLVIEW, count) != 0) return -1;
            PointerByReference item = new PointerByReference();
            for (int index = 0; index < count.getValue(); index++) {
                // IFolderView::Item allocates the relative PIDL with the COM allocator.
                if (folder.call(6, index, item) != 0) continue;
                Pointer pidl = item.getValue();
                try {
                    if (samePidl(pidl, icon.pidl)) return index;
                } finally {
                    Ole32.INSTANCE.CoTaskMemFree(pidl);
                }
            }
            return -1;
        }

        private static boolean samePidl(Pointer pidl, byte[] expected) {
            int size = ShellItems.INSTANCE.ILGetSize(pidl);
            return size == expected.length && Arrays.equals(pidl.getByteArray(0, size), expected);
        }

        private HANDLE openExplorerList() {
            IntByReference processId = new IntByReference();
            ListMessages.INSTANCE.GetWindowThreadProcessId(list, processId);
            HANDLE explorer = CrossProcess.INSTANCE.OpenProcess(EXPLORER_ACCESS, false, processId.getValue());
            if (explorer == null) return null;
            if (!bitnessMatches(explorer)) {
                CrossProcess.INSTANCE.CloseHandle(explorer);
                return null;
            }
            return explorer;
        }

        // A pointer-sized LPARAM only travels between processes of the same bitness.
        private static boolean bitnessMatches(HANDLE process) {
            IntByReference wow64 = new IntByReference();
            return CrossProcess.INSTANCE.IsWow64Process(process, wow64) && (wow64.getValue() == 0) == (Native.POINTER_SIZE == 8);
        }

        private boolean sendListMessage(int message, WPARAM wParam, LPARAM lParam, IntPredicate outcome) {
            IntByReference result = new IntByReference();
            LRESULT sent = ListMessages.INSTANCE.SendMessageTimeout(list, message, wParam, lParam, SMTO_NORMAL, MESSAGE_TIMEOUT_MS, result);
            return sent.longValue() != 0 && outcome.test(result.getValue());
        }

        /** Reads a list item position inside Explorer and returns it, or null when any step fails. */
        private POINT remotePosition(int index) {
            HANDLE explorer = openExplorerList();
            if (explorer == null) return null;
            try {
                Pointer remote = CrossProcess.INSTANCE.VirtualAllocEx(explorer, null, new SIZE_T(POINT_SIZE), MEM_COMMIT, PAGE_READWRITE);
                if (remote == null) return null;
                try {
                    Memory position = new Memory(POINT_SIZE);
                    // The list handler returns TRUE on success; a failed send leaves the buffer at zero.
                    if (!sendListMessage(LVM_GETITEMPOSITION, new WPARAM(index), new LPARAM(Pointer.nativeValue(remote)), value -> value != 0))
                        return null;
                    if (!CrossProcess.INSTANCE.ReadProcessMemory(explorer, remote, position, new SIZE_T(POINT_SIZE), new IntByReference()))
                        return null;
                    return new POINT(position.getInt(0), position.getInt(4));
                } finally {
                    CrossProcess.INSTANCE.VirtualFreeEx(explorer, remote, new SIZE_T(0), MEM_RELEASE);
                }
            } finally {
                CrossProcess.INSTANCE.CloseHandle(explorer);
            }
        }

        private boolean positionsMatch(int index, Icon icon) {
            POINT position = remotePosition(index);
            return position != null && position.x == icon.position.x && position.y == icon.position.y;
        }

        // LVM_DELETEITEM takes the item index directly; only the position probe needs remote memory.
        private boolean deleteViewItem(int index) {
            return sendListMessage(LVM_DELETEITEM, new WPARAM(index), new LPARAM(0), value -> value == TARGET_REMOVED);
        }

        /** A full desktop refresh makes Explorer re-enumerate the folder and view-hidden icons reappear. */
        void refreshDesktop() {
            ShellNotifications.INSTANCE.SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, null, null);
        }

        private Point readPosition(Icon icon) {
            try (Memory pidl = new Memory(icon.pidl.length)) {
                pidl.write(0, icon.pidl, 0, icon.pidl.length);
                return readPosition(pidl);
            }
        }

        private Point readPosition(Pointer pidl) {
            POINT position = new POINT();
            // IFolderView::GetItemPosition
            return folder.call(11, pidl, position) == 0 ? new Point(position.x, position.y) : null;
        }

        private boolean setPosition(Icon icon, Point target) {
            try (Memory pidl = new Memory(icon.pidl.length)) {
                pidl.write(0, icon.pidl, 0, icon.pidl.length);
                POINT position = new POINT(target.x, target.y);
                // IFolderView::SelectAndPositionItems with positioning only.
                return folder.call(16, 1, new Pointer[]{pidl}, position, SVSI_POSITIONITEM) == 0;
            }
        }

        @Override public void close() {
            try {
                folder.close();
            } finally {
                if (uninitialize) Ole32.INSTANCE.CoUninitialize();
            }
        }
    }
}
