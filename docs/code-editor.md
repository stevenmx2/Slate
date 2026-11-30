# Slate code editor

Slate uses the open-source [Sora Editor 0.23.6](https://github.com/Rosemoe/sora-editor/tree/0.23.6) (LGPL-2.1-or-later) by Rosemoe and contributors. The editor UI, lightweight TextMate grammars and themes are Slate implementations. No MiXplorer code is included.

The local editor reads at most 8 MiB, preserves supported BOMs and encoding, and rejects binary input or unsafe writes. Atomic sibling replacement is required for saving; unsupported filesystems and protected files can be opened externally.
