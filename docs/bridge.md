# Vaults in Obsidian's app storage

Obsidian for Android can keep a vault in its own app folder (`Android/data/md.obsidian/files`). Android locks that folder for every other app, and no permission changes that. The **Vaultbell Bridge** plugin runs inside Obsidian, where the vault is readable, and hands the reminders over through a small folder both apps can open.

```
Obsidian (app storage)                 shared folder                     Vaultbell
open tasks with a date  ── plugin ──►  vaultbell-tasks.txt  ──────────►  reminders, alarms
[x] in the note         ◄── plugin ──  vaultbell-done.txt   ◄──────────  "Done"
```

## Setup

1. Create a folder in shared storage, for example `Documents/Vaultbell`.
2. Install Vaultbell Bridge in Obsidian on the phone. In its settings tap **Choose folder**, allow file access and pick that folder.
3. In Vaultbell choose the **same folder** as vault folder. Vaultbell recognizes the handover and takes over the vault name.
4. Optional: switch on *Settings → Done and log → Write done to note*.

Do the steps in this order: Vaultbell decides when the folder is chosen whether it is a vault or a handover folder.

## Good to know

- The plugin only runs while Obsidian is open. New and changed tasks arrive after the next time you open Obsidian, like with Obsidian Sync. Alarms already set ring on time without Obsidian.
- Only open tasks with a date and date properties are handed over, never whole notes. The folder is in shared storage, so apps with access to all files can read it. Folders can be left out in the plugin.
- "Done" is checked off in the note the next time Obsidian is open. The plugin changes a line only if its text is still exactly the same. Repeating tasks are never changed.
- One vault per handover folder.
- If the handover file is missing or incomplete, Vaultbell keeps all reminders and shows a note in the settings.

## File format (version 1)

UTF-8, `\n` line breaks. Each file has exactly one writer. The last line is `end N` with N = number of lines between header and `end`; a file without a matching `end` line is ignored.

`vaultbell-tasks.txt`, written by the plugin:

```
vaultbell-tasks 1
vault MyVault
exported 1798540000000
ack 12-1798530000000
@ Projects/Report.md
0 ---
2 reminder: 2026-11-20T18:30
4 ---
9 - [ ] Call the dentist (@2026-11-14 18:30)
end 8
```

- `vault` name for `obsidian://` links, `exported` time in epoch milliseconds.
- `ack` id of a `vaultbell-done.txt` entry the plugin has handled. Vaultbell then removes the entry, and the plugin drops the `ack`.
- `@ path` starts a note. Following lines: 0-based line number, one space, the raw line. Which date formats count is decided by Vaultbell's detection settings.
- Lines in code blocks are not handed over.

`vaultbell-done.txt`, written by Vaultbell:

```
vaultbell-done 1
@ Projects/Report.md
12-1798530000000 9 - [ ] Call the dentist (@2026-11-14 18:30)
end 2
```

Entry: id, 0-based line number, raw line as last handed over.
