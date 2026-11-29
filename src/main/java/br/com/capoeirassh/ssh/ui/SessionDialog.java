package br.com.capoeirassh.ssh.ui;

import br.com.capoeirassh.ssh.model.CredentialEntry;
import br.com.capoeirassh.ssh.model.SessionIconType;
import br.com.capoeirassh.ssh.model.SessionInfo;
import br.com.capoeirassh.ssh.model.TunnelSpec;
import br.com.capoeirassh.ssh.storage.CredentialStore;
import br.com.capoeirassh.ssh.storage.SessionStorage;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.*;
import org.eclipse.swt.widgets.*;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

public class SessionDialog {

    private final Shell  parent;
    private final String preselectedGroup;
    private SessionInfo  editing;
    private SessionInfo  result;
    /** Password/passphrase just typed for manual auth (not saved to the vault) — used
     *  once to pre-fill the first Connect dialog so the user isn't asked to retype it. */
    private char[]        enteredPassword;

    public SessionDialog(Shell parent, String preselectedGroup) {
        this.parent           = parent;
        this.preselectedGroup = preselectedGroup;
    }

    public void setEditing(SessionInfo s) { this.editing = s; }

    /** Non-null only right after {@link #open()} returns a session created/edited with
     *  manual (non-saved) credentials. */
    public char[] getEnteredPassword() { return enteredPassword; }

    public SessionInfo open() {
        Shell dlg = new Shell(parent, SWT.APPLICATION_MODAL | SWT.DIALOG_TRIM | SWT.RESIZE);
        dlg.setText(editing == null ? "New Session" : "Edit Session");
        AppIcon.apply(dlg);
        center(dlg, parent);

        GridLayout gl = new GridLayout(2, false);
        gl.marginWidth = 16; gl.marginHeight = 12; gl.verticalSpacing = 7;
        dlg.setLayout(gl);

        // ── Type ──────────────────────────────────────────────────────────────
        label(dlg, "Type:");
        Combo cmbType = new Combo(dlg, SWT.DROP_DOWN | SWT.READ_ONLY);
        cmbType.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        cmbType.setItems("SSH", "Serial (RS232)");
        cmbType.select(0);

        // ── Fixed fields ──────────────────────────────────────────────────────
        label(dlg, "Display name:");
        Text txtName = text(dlg);
        txtName.setMessage("e.g. Production Web");

        Label lblHost = label(dlg, "Host:");
        Text txtHost = text(dlg);

        Label lblPort = label(dlg, "Port:");
        Text txtPort = text(dlg);
        txtPort.setText("22");

        List<String> groups;
        try { groups = SessionStorage.loadGroups(); } catch (Exception e) { groups = List.of(); }
        label(dlg, "Group:");
        Combo cmbGroup = new Combo(dlg, SWT.DROP_DOWN);
        cmbGroup.setLayoutData(fill());
        cmbGroup.add("(none)");
        for (String g : groups) cmbGroup.add(g);
        cmbGroup.select(0);

        // ── Icon ──────────────────────────────────────────────────────────────
        final SessionIconType[] chosenIcon = { null };
        label(dlg, "Icon:");
        Button btnIcon = new Button(dlg, SWT.PUSH);
        btnIcon.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        Runnable refreshIconBtn = () -> {
            if (chosenIcon[0] != null) {
                btnIcon.setImage(SessionIconRegistry.get(chosenIcon[0], 16));
                btnIcon.setText(chosenIcon[0].getLabel());
            } else {
                btnIcon.setImage(null);
                btnIcon.setText("Choose Icon…");
            }
        };
        refreshIconBtn.run();
        btnIcon.addListener(SWT.Selection, e -> {
            chosenIcon[0] = new IconPickerDialog(dlg, chosenIcon[0]).open();
            refreshIconBtn.run();
        });

        // ── Tags ──────────────────────────────────────────────────────────────
        label(dlg, "Tags:");
        org.eclipse.swt.widgets.List listTags =
            new org.eclipse.swt.widgets.List(dlg, SWT.MULTI | SWT.BORDER | SWT.V_SCROLL);
        GridData gdTags = fill();
        gdTags.heightHint = 80;
        listTags.setLayoutData(gdTags);
        for (String t : br.com.capoeirassh.ssh.storage.TagRegistry.getAll()) listTags.add(t);
        listTags.setToolTipText(listTags.getItemCount() == 0
            ? "No tags yet — create some via the TAGS card on the Home tab."
            : "Ctrl/Shift-click to select up to 6 tags.");

        // ── Authentication ───────────────────────────────────────────────────
        CredentialStore store = CredentialStore.getInstance();
        final java.util.concurrent.atomic.AtomicReference<List<CredentialEntry>> credsRef =
            new java.util.concurrent.atomic.AtomicReference<>(List.of());
        // Tracks which saved credential (if any) is currently applied to the fields below.
        final int[]    lockedIdx      = {-1};
        final String[] lockedUsername = {null};

        Label lblUser = label(dlg, "Username:");
        Combo cmbUser = new Combo(dlg, SWT.DROP_DOWN);
        cmbUser.setLayoutData(fill());

        Label lblKeyFiller = new Label(dlg, SWT.NONE); // col-1 filler
        lblKeyFiller.setLayoutData(new GridData()); // explicit so the type-switch toggle below can set .exclude
        Button chkKey = new Button(dlg, SWT.CHECK);
        chkKey.setText("Use private key");
        chkKey.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Label lblKeyFile = label(dlg, "Key file:");
        Composite cmpKey = new Composite(dlg, SWT.NONE);
        GridData gdKey = fill();
        gdKey.widthHint = 280;   // cap the key-path row so long paths don't stretch the dialog
        cmpKey.setLayoutData(gdKey);
        GridLayout gk = new GridLayout(2, false); gk.marginWidth = 0; gk.marginHeight = 0;
        cmpKey.setLayout(gk);
        Text txtKey = new Text(cmpKey, SWT.BORDER | SWT.READ_ONLY | SWT.SINGLE);
        txtKey.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        // Show full path in tooltip when truncated
        txtKey.addListener(SWT.Modify, e -> txtKey.setToolTipText(txtKey.getText()));
        Button btnBrowse = new Button(cmpKey, SWT.PUSH); btnBrowse.setText("…");

        Label lblPwd = label(dlg, "Password:");
        Text  txtPwd = PasswordField.create(dlg, fill());
        // PasswordField.create() wraps the Text in its own Composite (Text + hold-to-reveal eye
        // button) and it's that wrapping Composite — not txtPwd itself — that actually occupies
        // the cell in dlg's outer grid. The type-switch toggle below must hide/exclude THIS, or
        // the password row silently stays in the grid (and visible) when Serial is selected.
        Composite cmpPwd = txtPwd.getParent();
        // Scrub the native widget buffer on every dispose path — a typed password/passphrase,
        // or one pre-filled from a saved credential, shouldn't linger in the OS text control
        // after this dialog closes.
        dlg.addDisposeListener(e -> PasswordField.scrub(txtPwd));

        Label lblSaveCredFiller = new Label(dlg, SWT.NONE); // col-1 filler
        lblSaveCredFiller.setLayoutData(new GridData()); // explicit so the type-switch toggle below can set .exclude
        Button btnSaveCred = new Button(dlg, SWT.PUSH);
        btnSaveCred.setText("Save Credential…");
        btnSaveCred.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        // ── Legacy algorithm fallback — SSH only ─────────────────────────────
        // Lives here, on the saved session, rather than in the Configuration Setting dialog
        // reachable from a running tab: this option exists precisely for servers we CANNOT
        // connect to, where no tab is ever created and that dialog is therefore unreachable.
        Label lblCompat = label(dlg, "Compatibility:");
        Button chkLegacy = new Button(dlg, SWT.CHECK);
        chkLegacy.setText("Allow legacy algorithms for old devices (ssh-rsa / SHA-1)");
        chkLegacy.setToolTipText(
            "Some older network equipment only supports algorithms that\n"
          + "modern SSH disabled, and fails during negotiation before\n"
          + "authentication. Enabling this offers them as a fallback — a\n"
          + "server that supports modern algorithms still uses those.\n"
          + "Leave off unless a device needs it: these algorithms rely on\n"
          + "SHA-1, which weakens the host key check that detects a\n"
          + "man-in-the-middle.");
        chkLegacy.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        // Same source the Configuration block below uses: the session being edited, or the
        // saved defaults for a brand-new one — so this option inherits from "default settings
        // for new sessions" exactly like every other setting does.
        chkLegacy.setSelection(editing != null
            ? editing.legacyAlgorithms
            : br.com.capoeirassh.ssh.storage.SessionDefaults.get().legacyAlgorithms);

        // ── Serial (RS232) config — shown only when Type = Serial (RS232) ─────
        Label lblSerialPort = label(dlg, "Serial port:");
        Composite cmpSerialPort = new Composite(dlg, SWT.NONE);
        cmpSerialPort.setLayoutData(fill());
        GridLayout glSerialPort = new GridLayout(2, false);
        glSerialPort.marginWidth = 0; glSerialPort.marginHeight = 0; glSerialPort.horizontalSpacing = 6;
        cmpSerialPort.setLayout(glSerialPort);
        Combo cmbSerialPort = new Combo(cmpSerialPort, SWT.DROP_DOWN);
        cmbSerialPort.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Button btnRefreshPorts = new Button(cmpSerialPort, SWT.PUSH);
        btnRefreshPorts.setText("Refresh");
        Runnable refreshPorts = () -> {
            String current = cmbSerialPort.getText();
            cmbSerialPort.removeAll();
            for (String pn : br.com.capoeirassh.ssh.serial.SerialConnection.listPortNames()) cmbSerialPort.add(pn);
            cmbSerialPort.setText(current);
        };
        refreshPorts.run();
        btnRefreshPorts.addListener(SWT.Selection, e -> refreshPorts.run());

        Label lblBaud = label(dlg, "Baud rate:");
        Combo cmbBaud = new Combo(dlg, SWT.DROP_DOWN);
        cmbBaud.setLayoutData(fill());
        cmbBaud.setItems("300", "1200", "2400", "4800", "9600", "19200", "38400", "57600", "115200", "230400");
        cmbBaud.setText("9600");

        Label lblDataBits = label(dlg, "Data bits:");
        Combo cmbDataBits = new Combo(dlg, SWT.DROP_DOWN | SWT.READ_ONLY);
        cmbDataBits.setLayoutData(fill());
        cmbDataBits.setItems("5", "6", "7", "8");
        cmbDataBits.select(3);

        Label lblParity = label(dlg, "Parity:");
        Combo cmbParity = new Combo(dlg, SWT.DROP_DOWN | SWT.READ_ONLY);
        cmbParity.setLayoutData(fill());
        cmbParity.setItems("None", "Odd", "Even", "Mark", "Space");
        cmbParity.select(0);

        Label lblStopBits = label(dlg, "Stop bits:");
        Combo cmbStopBits = new Combo(dlg, SWT.DROP_DOWN | SWT.READ_ONLY);
        cmbStopBits.setLayoutData(fill());
        cmbStopBits.setItems("1", "2");
        cmbStopBits.select(0);

        Label lblFlowControl = label(dlg, "Flow control:");
        Combo cmbFlowControl = new Combo(dlg, SWT.DROP_DOWN | SWT.READ_ONLY);
        cmbFlowControl.setLayoutData(fill());
        cmbFlowControl.setItems("None", "RTS/CTS (hardware)", "XON/XOFF (software)");
        cmbFlowControl.select(0);

        Label lblEchoFiller = new Label(dlg, SWT.NONE); // col-1 filler
        lblEchoFiller.setLayoutData(new GridData()); // explicit so the type-switch toggle below can set .exclude
        Button chkLocalEcho = new Button(dlg, SWT.CHECK);
        chkLocalEcho.setText("Local echo (device doesn't echo typed characters back)");
        chkLocalEcho.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Label lblImplicitCrFiller = new Label(dlg, SWT.NONE); // col-1 filler
        lblImplicitCrFiller.setLayoutData(new GridData()); // explicit so the type-switch toggle below can set .exclude
        Button chkImplicitCr = new Button(dlg, SWT.CHECK);
        chkImplicitCr.setText("Add CR to every LF (device ends lines with a bare LF)");
        chkImplicitCr.setToolTipText("Display only — nothing sent changes. Needed for Arduino/ESP32 and most "
            + "embedded firmware, which print lines ending in just \\n; without it each new line starts "
            + "where the previous one ended. Harmless for a device that already sends CR+LF.");
        chkImplicitCr.setSelection(true);
        chkImplicitCr.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        final String LOCKED_ITEM = "🔒  Vault is locked — click to unlock";
        Runnable reloadCredItems = () -> {
            List<CredentialEntry> creds = store.isUnlocked() ? store.getAll() : List.of();
            credsRef.set(creds);
            String currentText = cmbUser.getText();
            cmbUser.removeAll();
            if (!store.isUnlocked()) {
                cmbUser.add(LOCKED_ITEM);
            } else {
                for (CredentialEntry ce : creds) cmbUser.add(ce.toString());
            }
            cmbUser.setText(currentText);
        };
        reloadCredItems.run();

        Runnable updateKeyRow = () -> {
            boolean useKey = chkKey.getSelection();
            lblKeyFile.setVisible(useKey);
            cmpKey.setVisible(useKey);
            ((GridData) lblKeyFile.getLayoutData()).exclude = !useKey;
            ((GridData) cmpKey.getLayoutData()).exclude = !useKey;
            lblPwd.setText(useKey ? "Passphrase:" : "Password:");
            txtPwd.setMessage(useKey ? "(optional)" : "");
            // Keep the current width fixed — only recompute height
            int fixedWidth = dlg.getSize().x;
            dlg.layout(true, true);
            int newHeight = dlg.computeSize(fixedWidth, SWT.DEFAULT).y;
            dlg.setSize(fixedWidth, newHeight);
            center(dlg, parent);
        };

        // ── Type switch: SSH fields vs. Serial fields ────────────────────────
        Control[] sshOnlyControls = {
            lblHost, txtHost, lblPort, txtPort,
            lblUser, cmbUser, lblKeyFiller, chkKey, lblKeyFile, cmpKey, lblPwd, cmpPwd,
            lblSaveCredFiller, btnSaveCred, lblCompat, chkLegacy
        };
        Control[] serialOnlyControls = {
            lblSerialPort, cmpSerialPort, lblBaud, cmbBaud, lblDataBits, cmbDataBits,
            lblParity, cmbParity, lblStopBits, cmbStopBits, lblFlowControl, cmbFlowControl,
            lblEchoFiller, chkLocalEcho, lblImplicitCrFiller, chkImplicitCr
        };
        // The Tunnels row is created further down (it sits after the Configuration button), so it
        // is filled in later; applyTypeVisibility reads it through this holder.
        final Control[][] tunnelRow = { new Control[0] };
        Runnable applyTypeVisibility = () -> {
            boolean serial = cmbType.getSelectionIndex() == 1;
            for (Control c : sshOnlyControls) {
                c.setVisible(!serial);
                ((GridData) c.getLayoutData()).exclude = serial;
            }
            for (Control c : tunnelRow[0]) {
                c.setVisible(!serial);
                ((GridData) c.getLayoutData()).exclude = serial;
            }
            for (Control c : serialOnlyControls) {
                c.setVisible(serial);
                ((GridData) c.getLayoutData()).exclude = !serial;
            }
            // Reconciles the key-file row's own visibility against chkKey's checked state —
            // it was just force-hidden above along with the rest of the SSH block.
            if (!serial) updateKeyRow.run();
            int fixedWidth = dlg.getSize().x;
            dlg.layout(true, true);
            int newHeight = dlg.computeSize(fixedWidth, SWT.DEFAULT).y;
            dlg.setSize(fixedWidth, newHeight);
            center(dlg, parent);
        };
        cmbType.addListener(SWT.Selection, e -> applyTypeVisibility.run());

        // Fills the dependent fields from the credential at lockedIdx and grays them out.
        Runnable[] applyLockedCredential = new Runnable[1];
        applyLockedCredential[0] = () -> {
            List<CredentialEntry> creds = credsRef.get();
            if (lockedIdx[0] < 0 || lockedIdx[0] >= creds.size()) return;
            CredentialEntry ce = creds.get(lockedIdx[0]);
            // Show the credential label (falls back to username when label is blank)
            String display = ce.toString();
            lockedUsername[0] = display;
            cmbUser.setText(display);
            boolean useKey = ce.keyPath != null && !ce.keyPath.isBlank();
            chkKey.setSelection(useKey);
            txtKey.setText(useKey ? ce.keyPath : "");
            txtPwd.setTextChars(ce.password);
            chkKey.setEnabled(false);
            txtPwd.setEditable(false);
            btnBrowse.setEnabled(false);
            updateKeyRow.run();
        };
        Runnable unlockFields = () -> {
            chkKey.setEnabled(true);
            txtPwd.setEditable(true);
            btnBrowse.setEnabled(true);
        };

        cmbUser.addListener(SWT.Selection, e -> {
            int idx = cmbUser.getSelectionIndex();
            // Locked-vault sentinel item selected → prompt unlock
            if (!store.isUnlocked()) {
                cmbUser.setText("");
                if (new MasterPasswordDialog(dlg).open()) {
                    reloadCredItems.run();
                    // Reopen the dropdown showing the now-populated credentials
                    Display d = dlg.getDisplay();
                    d.asyncExec(() -> {
                        if (cmbUser.isDisposed()) return;
                        cmbUser.setFocus();
                        Event down = new Event(); down.type = SWT.KeyDown;
                        down.keyCode = SWT.ARROW_DOWN; down.stateMask = SWT.ALT;
                        d.post(down);
                        Event up = new Event(); up.type = SWT.KeyUp;
                        up.keyCode = SWT.ARROW_DOWN;
                        d.post(up);
                    });
                }
                return;
            }
            List<CredentialEntry> creds = credsRef.get();
            if (idx < 0 || idx >= creds.size()) return;
            lockedIdx[0] = idx;
            applyLockedCredential[0].run();
        });
        cmbUser.addListener(SWT.Modify, e -> {
            if (lockedIdx[0] >= 0 && !cmbUser.getText().equals(lockedUsername[0])) {
                lockedIdx[0] = -1;
                lockedUsername[0] = null;
                unlockFields.run();
            }
        });

        btnBrowse.addListener(SWT.Selection, e -> {
            FileDialog fd = new FileDialog(dlg, SWT.OPEN);
            fd.setText("Select private key");
            String path = fd.open();
            if (path != null) txtKey.setText(path);
        });
        chkKey.addListener(SWT.Selection, e -> updateKeyRow.run());

        btnSaveCred.addListener(SWT.Selection, e -> {
            String user = cmbUser.getText().trim();
            if (user.isEmpty()) { alert(dlg, "Username is required."); return; }
            boolean useKey = chkKey.getSelection();
            if (useKey && txtKey.getText().trim().isEmpty()) { alert(dlg, "Key file is required."); return; }
            if (!store.isUnlocked() && !new MasterPasswordDialog(dlg).open()) return;

            InputDialog labelDlg = new InputDialog(dlg, "Save Credential", "Credential label:");
            labelDlg.setInitialValue(user);
            String label = labelDlg.open();
            if (label == null) return;

            CredentialEntry ce = new CredentialEntry();
            ce.label    = label.trim();
            ce.username = user;
            ce.password = txtPwd.getTextChars();
            ce.keyPath  = useKey ? txtKey.getText().trim() : "";

            // addOrUpdate() calls CredentialStore.persist(), which AES-GCM encrypts and writes
            // the whole vault file to disk — background it, same pattern used elsewhere.
            btnSaveCred.setEnabled(false);
            Display display = dlg.getDisplay();
            Thread.ofVirtual().name("credential-save").start(() -> {
                String errorMessage = null;
                try { store.addOrUpdate(ce); }
                catch (Exception ex) { errorMessage = ex.getMessage(); }
                String finalError = errorMessage;
                display.asyncExec(() -> {
                    if (dlg.isDisposed()) return;
                    btnSaveCred.setEnabled(true);
                    if (finalError != null) {
                        alert(dlg, "Could not save credential:\n" + finalError);
                        return;
                    }
                    reloadCredItems.run();
                    List<CredentialEntry> creds = credsRef.get();
                    for (int i = 0; i < creds.size(); i++) {
                        if (creds.get(i).id.equals(ce.id)) { lockedIdx[0] = i; break; }
                    }
                    applyLockedCredential[0].run();
                });
            });
        });

        // ── Configuration (logging / appearance / terminal type / backspace) ───
        final br.com.capoeirassh.ssh.model.ConfigurationSettings[] config = {
            editing != null
                ? br.com.capoeirassh.ssh.model.ConfigurationSettings.fromSession(editing)
                : br.com.capoeirassh.ssh.storage.SessionDefaults.get()
        };

        new Label(dlg, SWT.NONE); // col-1 filler
        Button btnConfig = new Button(dlg, SWT.PUSH);
        btnConfig.setText("Configuration Setting…");
        btnConfig.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        btnConfig.addListener(SWT.Selection, e -> {
            boolean isSerialNow = cmbType.getSelectionIndex() == 1;
            String hostHint = isSerialNow ? cmbSerialPort.getText().trim() : txtHost.getText().trim();
            ConfigurationSettingsDialog cfgDlg = new ConfigurationSettingsDialog(
                dlg, "Configuration Setting", config[0], hostHint, isSerialNow);
            if (cfgDlg.open()) config[0] = cfgDlg.getResult();
        });

        // ── Tunnels (SSH port-forwards) — SSH sessions only ─────────────────────
        final java.util.concurrent.atomic.AtomicReference<List<TunnelSpec>> tunnels =
            new java.util.concurrent.atomic.AtomicReference<>(new java.util.ArrayList<>());
        if (editing != null) for (TunnelSpec t : editing.tunnels) tunnels.get().add(t.copy());

        Label lblTunnelFiller = new Label(dlg, SWT.NONE);
        lblTunnelFiller.setLayoutData(new GridData());
        Button btnTunnels = new Button(dlg, SWT.PUSH);
        btnTunnels.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        Runnable refreshTunnelsBtn = () -> btnTunnels.setText(
            tunnels.get().isEmpty() ? "Tunnels…" : "Tunnels (" + tunnels.get().size() + ")…");
        refreshTunnelsBtn.run();
        btnTunnels.addListener(SWT.Selection, e -> {
            List<TunnelSpec> edited = new TunnelsDialog(dlg, tunnels.get()).open();
            if (edited != null) { tunnels.set(edited); refreshTunnelsBtn.run(); }
        });
        tunnelRow[0] = new Control[] { lblTunnelFiller, btnTunnels };

        // ── Buttons ───────────────────────────────────────────────────────────
        new Label(dlg, SWT.NONE);
        Composite cmpBtns = new Composite(dlg, SWT.NONE);
        cmpBtns.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, true, false));
        RowLayout rlBtn = new RowLayout(SWT.HORIZONTAL); rlBtn.spacing = 8;
        cmpBtns.setLayout(rlBtn);
        Button btnSave   = new Button(cmpBtns, SWT.PUSH); btnSave.setText("Save");
        Button btnCancel = new Button(cmpBtns, SWT.PUSH); btnCancel.setText("Cancel");
        dlg.setDefaultButton(btnSave);

        // ── Pre-fill ──────────────────────────────────────────────────────────
        reloadCredItems.run();
        if (editing != null) {
            txtName.setText(editing.name);
            txtHost.setText(editing.host);
            txtPort.setText(String.valueOf(editing.port));
            if (editing.connectionType == SessionInfo.ConnectionType.SERIAL) {
                cmbType.select(1);
                cmbSerialPort.setText(editing.serialPortName);
                cmbBaud.setText(String.valueOf(editing.serialBaudRate));
                int dataBitsIdx = editing.serialDataBits - 5; // items are "5","6","7","8"
                cmbDataBits.select(dataBitsIdx >= 0 && dataBitsIdx <= 3 ? dataBitsIdx : 3);
                cmbParity.select(editing.serialParity.ordinal());
                cmbStopBits.select(editing.serialStopBits == 2 ? 1 : 0);
                cmbFlowControl.select(switch (editing.serialFlowControl) {
                    case RTS_CTS -> 1; case XON_XOFF -> 2; default -> 0;
                });
                chkLocalEcho.setSelection(editing.serialLocalEcho);
                chkImplicitCr.setSelection(editing.serialImplicitCr);
            }
            if (!editing.group.isBlank()) {
                int idx = cmbGroup.indexOf(editing.group);
                if (idx >= 0) cmbGroup.select(idx);
            }
            if (editing.iconType != null && !editing.iconType.isBlank()) {
                chosenIcon[0] = SessionIconType.fromKey(editing.iconType);
                refreshIconBtn.run();
            }
            if (editing.tags != null && !editing.tags.isEmpty()) {
                for (int i = 0; i < listTags.getItemCount(); i++)
                    if (editing.tags.contains(listTags.getItem(i))) listTags.select(i);
            }

            boolean linkedToCredential = false;
            if (editing.credentialId != null && !editing.credentialId.isBlank()) {
                List<CredentialEntry> cl = credsRef.get();
                int foundIdx = indexOfCredential(cl, editing.credentialId);
                // Vault likely locked (fresh app start) — try to unlock once so an
                // existing credential link isn't silently dropped if the user saves.
                if (foundIdx < 0 && !store.isUnlocked() && new MasterPasswordDialog(dlg).open()) {
                    reloadCredItems.run();
                    cl = credsRef.get();
                    foundIdx = indexOfCredential(cl, editing.credentialId);
                }
                if (foundIdx >= 0) { lockedIdx[0] = foundIdx; linkedToCredential = true; }
            }
            if (linkedToCredential) {
                applyLockedCredential[0].run();
            } else {
                cmbUser.setText(Objects.requireNonNullElse(editing.username, ""));
                boolean useKey = editing.authType == SessionInfo.AuthType.PRIVATE_KEY;
                chkKey.setSelection(useKey);
                if (useKey) txtKey.setText(Objects.requireNonNullElse(editing.keyPath, ""));
            }
        } else if (preselectedGroup != null && !preselectedGroup.isBlank()) {
            int idx = cmbGroup.indexOf(preselectedGroup);
            if (idx >= 0) cmbGroup.select(idx);
        }
        updateKeyRow.run();
        applyTypeVisibility.run();

        // Reverse-DNS lookup: fires in background when host field loses focus so the
        // result is ready (or timed out) by the time the user clicks Save.
        final java.util.concurrent.atomic.AtomicReference<String> reverseDnsRef =
            new java.util.concurrent.atomic.AtomicReference<>(null);
        final String[] lastLookedUpHost = {null};
        Runnable startDnsLookup = () -> {
            String h = txtHost.getText().trim();
            if (h.isEmpty() || h.equals(lastLookedUpHost[0])) return;
            lastLookedUpHost[0] = h;
            reverseDnsRef.set(null);
            Thread.ofVirtual().name("rdns-lookup").start(() -> {
                try {
                    reverseDnsRef.set(java.net.InetAddress.getByName(h).getCanonicalHostName());
                } catch (Exception ignored) {}
            });
        };
        txtHost.addListener(SWT.FocusOut, e -> startDnsLookup.run());
        // In edit mode the host is already filled — start the lookup immediately.
        if (editing != null && !editing.host.isBlank()) startDnsLookup.run();

        // Host + port validation: red background and disabled Save on invalid input.
        Display dsp = dlg.getDisplay();
        Color colorErrBg = new Color(dsp, 255, 205, 205);
        dlg.addListener(SWT.Dispose, e -> colorErrBg.dispose());
        Runnable validateFields = () -> {
            // Host/port validity only gates Save for an SSH session — a Serial session's
            // required field (serial port) is checked on Save itself, like username/key file
            // are for SSH, since jSerialComm's port list can't be "invalid" the way a
            // hand-typed hostname/port can.
            if (cmbType.getSelectionIndex() == 1) {
                txtHost.setBackground(null);
                txtPort.setBackground(null);
                btnSave.setEnabled(true);
                return;
            }
            String h = txtHost.getText().trim();
            boolean hostBad = !h.isEmpty() && !isHostValid(h);
            txtHost.setBackground(hostBad ? colorErrBg : null);

            boolean portBad = !isPortValid(txtPort.getText());
            txtPort.setBackground(portBad ? colorErrBg : null);

            btnSave.setEnabled(!hostBad && !portBad);
        };
        txtHost.addListener(SWT.Modify, e -> validateFields.run());
        cmbType.addListener(SWT.Selection, e -> validateFields.run());
        txtPort.addListener(SWT.Modify, e -> validateFields.run());
        validateFields.run();

        dlg.pack();
        dlg.setSize(Math.max(dlg.getSize().x, 460), dlg.getSize().y);
        center(dlg, parent);

        // ── Save ──────────────────────────────────────────────────────────────
        btnCancel.addListener(SWT.Selection, e -> dlg.dispose());

        btnSave.addListener(SWT.Selection, e -> {
            boolean isSerial = cmbType.getSelectionIndex() == 1;

            List<String> tags = new java.util.ArrayList<>(java.util.Arrays.asList(listTags.getSelection()));
            if (tags.size() > 6) { alert(dlg, "Up to 6 tags allowed."); return; }

            // Mutate a copy, never `editing` itself — if SessionStorage.save() below fails and
            // the user then clicks Cancel instead of retrying, editing (still referenced by
            // SessionsTab's caches/menu closures) must be left exactly as it was, not stuck
            // holding these in-progress, never-persisted edits.
            SessionInfo s = editing != null ? editing.copy() : new SessionInfo();
            String oldGroup = editing != null ? editing.group : null;
            s.name  = txtName.getText().trim();
            String groupText = cmbGroup.getText().trim();
            s.group = (groupText.isEmpty() || groupText.equals("(none)")) ? "" : groupText;
            s.iconType = chosenIcon[0] != null ? chosenIcon[0].getKey() : "";
            s.tags = tags;

            if (isSerial) {
                String portName = cmbSerialPort.getText().trim();
                if (portName.isEmpty()) { alert(dlg, "Serial port is required."); return; }

                s.connectionType    = SessionInfo.ConnectionType.SERIAL;
                s.serialPortName    = portName;
                s.serialBaudRate    = parseBaud(cmbBaud.getText());
                s.serialDataBits    = parseIntSafe(cmbDataBits.getText(), 8);
                s.serialParity      = SessionInfo.SerialParity.values()[cmbParity.getSelectionIndex()];
                s.serialStopBits    = cmbStopBits.getSelectionIndex() == 1 ? 2 : 1;
                s.serialFlowControl = switch (cmbFlowControl.getSelectionIndex()) {
                    case 1  -> SessionInfo.SerialFlowControl.RTS_CTS;
                    case 2  -> SessionInfo.SerialFlowControl.XON_XOFF;
                    default -> SessionInfo.SerialFlowControl.NONE;
                };
                s.serialLocalEcho = chkLocalEcho.getSelection();
                s.serialImplicitCr = chkImplicitCr.getSelection();
                // No network/credentials concept for a local serial link — never leave these
                // populated from a prior SSH edit of the same session.
                s.host = ""; s.port = 22; s.username = "";
                s.authType = SessionInfo.AuthType.PASSWORD;
                s.keyPath = ""; s.credentialId = "";
                s.tunnels = new java.util.ArrayList<>();

                config[0].applyTo(s);
                if (s.name.isEmpty()) s.name = s.serialPortName;
            } else {
                String host = txtHost.getText().trim();
                if (host.isEmpty()) { alert(dlg, "Host is required."); return; }

                s.connectionType = SessionInfo.ConnectionType.SSH;
                s.host = host;
                s.port = parsePort(txtPort.getText());
                s.tunnels = new java.util.ArrayList<>();
                for (TunnelSpec t : tunnels.get()) s.tunnels.add(t.copy());

                String user = cmbUser.getText().trim();

                // Editing a vault-linked session while the vault stayed locked (unlock cancelled,
                // or the credential was deleted): the user could neither see nor change the
                // credential, so preserve the original link instead of silently downgrading to
                // manual auth and wiping credentialId. Guarded to the case where the auth fields
                // still match what the pre-fill restored from the session — any edit to them
                // signals a deliberate switch.
                String  edUser    = editing != null && editing.username != null ? editing.username : "";
                String  edKey     = editing != null && editing.keyPath  != null ? editing.keyPath  : "";
                boolean edKeyMode = editing != null && editing.authType == SessionInfo.AuthType.PRIVATE_KEY;
                boolean authUntouched =
                    user.equals(edUser)
                    && chkKey.getSelection() == edKeyMode
                    && (!chkKey.getSelection() || txtKey.getText().trim().equals(edKey))
                    && txtPwd.getCharCount() == 0;
                boolean preserveLink =
                    lockedIdx[0] < 0 && editing != null
                    && editing.credentialId != null && !editing.credentialId.isBlank()
                    && authUntouched;

                if (preserveLink) {
                    // s already inherited authType/username/keyPath/credentialId from editing via
                    // copy(), so they're already correct — nothing to do.
                } else if (lockedIdx[0] >= 0) {
                    List<CredentialEntry> cur = credsRef.get();
                    if (lockedIdx[0] >= cur.size()) { alert(dlg, "Please select a saved credential."); return; }
                    CredentialEntry ce = cur.get(lockedIdx[0]);
                    boolean ceIsKey = ce.keyPath != null && !ce.keyPath.isBlank();
                    // A key-based credential must drive PRIVATE_KEY auth (session.keyPath is what
                    // SshConnection actually reads); a password credential keeps SAVED_CREDENTIAL,
                    // whose username/password are resolved from the vault at connect time.
                    s.authType = ceIsKey ? SessionInfo.AuthType.PRIVATE_KEY : SessionInfo.AuthType.SAVED_CREDENTIAL;
                    s.username = ceIsKey ? ce.username : "";
                    s.keyPath  = ceIsKey ? ce.keyPath  : "";
                    s.credentialId = ce.id;
                } else {
                    if (user.isEmpty()) { alert(dlg, "Username is required."); return; }
                    if (chkKey.getSelection()) {
                        String key = txtKey.getText().trim();
                        if (key.isEmpty()) { alert(dlg, "Key file is required."); return; }
                        s.authType = SessionInfo.AuthType.PRIVATE_KEY;
                        s.keyPath  = key;
                    } else {
                        s.authType = SessionInfo.AuthType.PASSWORD;
                        s.keyPath  = "";
                    }
                    s.username = user;
                    s.credentialId = "";
                }

                config[0].applyTo(s);
                // AFTER applyTo, deliberately: config[0] carries its own copy of this flag (so a
                // round trip through the Configuration Setting dialog doesn't drop it), and that
                // copy is whatever the session held when this dialog opened. The checkbox is the
                // user's current answer, so it has to win over the snapshot.
                s.legacyAlgorithms = chkLegacy.getSelection();

                if (s.name.isEmpty()) {
                    String u = !user.isEmpty() ? user : s.username;
                    String fqdn = reverseDnsRef.get();
                    String displayHost = (fqdn != null && !fqdn.equals(host)) ? fqdn : host;
                    s.name = (u.isEmpty() ? "" : u + "@") + displayHost;
                }
            }

            // SessionStorage.save()/delete() write to disk — background it so a slow/contended
            // ~/.capoeira doesn't freeze the window, same pattern used elsewhere in this dialog.
            btnSave.setEnabled(false);
            btnCancel.setEnabled(false);
            String originalSaveText = btnSave.getText();
            btnSave.setText("Saving…");
            Display display = dlg.getDisplay();
            Thread.ofVirtual().name("session-save").start(() -> {
                String errorMessage = null;
                try {
                    SessionStorage.save(s);
                    // Delete old file if group changed during edit
                    if (oldGroup != null && !oldGroup.equals(s.group)) {
                        SessionInfo ghost = new SessionInfo();
                        ghost.id    = s.id;
                        ghost.group = oldGroup;
                        try { SessionStorage.delete(ghost); } catch (IOException ignored) {}
                    }
                } catch (IOException ex) {
                    errorMessage = ex.getMessage();
                }
                String finalError = errorMessage;
                display.asyncExec(() -> {
                    if (dlg.isDisposed()) return;
                    if (finalError == null) {
                        result = s;
                        // Capture the just-typed password ONLY on the new-session manual path, and
                        // only after a successful save — so a failed/retried save never orphans an
                        // un-zeroed copy, and the edit path (which never consumes it) cannot leak it.
                        // The caller (openTerminal) zeroes this array after pre-filling the first
                        // Connect dialog.
                        if (editing == null && lockedIdx[0] < 0) enteredPassword = txtPwd.getTextChars();
                        dlg.dispose();
                    } else {
                        btnSave.setEnabled(true);
                        btnCancel.setEnabled(true);
                        btnSave.setText(originalSaveText);
                        alert(dlg, "Failed to save session:\n" + finalError);
                    }
                });
            });
        });

        dlg.open();
        Display display = parent.getDisplay();
        while (!dlg.isDisposed()) { if (!display.readAndDispatch()) display.sleep(); }
        return result;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static int indexOfCredential(List<CredentialEntry> creds, String id) {
        for (int i = 0; i < creds.size(); i++) if (creds.get(i).id.equals(id)) return i;
        return -1;
    }

    private static Label label(Composite p, String text) {
        Label l = new Label(p, SWT.NONE); l.setText(text);
        l.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));
        return l;
    }
    private static Text text(Composite p) {
        Text t = new Text(p, SWT.BORDER); t.setLayoutData(fill()); return t;
    }
    private static GridData fill() { return new GridData(SWT.FILL, SWT.CENTER, true, false); }
    private static int parsePort(String s) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return 22; }
    }
    private static int parseBaud(String s) {
        try {
            int v = Integer.parseInt(s.trim());
            return v > 0 ? v : 9600;
        } catch (NumberFormatException e) { return 9600; }
    }
    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }
    private static boolean isHostValid(String host) {
        if (host == null || host.isEmpty()) return false;
        // Anything that contains only digits and dots is treated as an IPv4 attempt.
        // It must be exactly 4 dot-separated groups, each 0-255.
        if (host.matches("[0-9.]+")) {
            String[] parts = host.split("\\.", -1);
            if (parts.length != 4) return false;
            for (String oct : parts) {
                if (oct.isEmpty()) return false;
                try {
                    int v = Integer.parseInt(oct);
                    if (v < 0 || v > 255) return false;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
            return true;
        }
        // IPv6 with brackets, e.g. [::1]
        if (host.startsWith("[") && host.endsWith("]"))
            return host.substring(1, host.length() - 1).matches("[0-9a-fA-F:]+");
        // IPv6 without brackets
        if (host.contains(":"))
            return host.matches("[0-9a-fA-F:]+");
        // Hostname / FQDN: labels of [a-z0-9-] separated by dots
        return host.matches("[a-zA-Z0-9]([a-zA-Z0-9\\-]*[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9\\-]*[a-zA-Z0-9])?)*");
    }

    private static boolean isPortValid(String port) {
        try {
            int v = Integer.parseInt(port.trim());
            return v >= 1 && v <= 65535;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void alert(Shell parent, String msg) {
        MessageBox mb = new MessageBox(parent, SWT.ICON_WARNING | SWT.OK); mb.setMessage(msg); mb.open();
    }
    private static void center(Shell child, Shell parent) {
        Rectangle rp = parent.getBounds(); Rectangle rc = child.getBounds();
        child.setLocation(rp.x + (rp.width - rc.width) / 2, rp.y + (rp.height - rc.height) / 2);
    }
}
