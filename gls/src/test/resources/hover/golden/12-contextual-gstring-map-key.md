<!-- profile: STANDARD_MARKDOWN -->
GString map key

```groovy
"key_${id}"
```

---

**Hazard:** GString keys do not equal String keys in Map lookups; call `.toString()` if looking up by String.

<!-- profile: VSCODE_RICH -->
<span style="color:var(--vscode-editorWarning-foreground);display:inline-block;border-radius:3px;">&nbsp;GString map key&nbsp;</span>

```groovy
"key_${id}"
```

---

**Hazard:** GString keys do not equal String keys in Map lookups; call `.toString()` if looking up by String.

<!-- profile: PLAIN_TEXT -->
GString map key

"key_${id}"

Hazard: GString keys do not equal String keys in Map lookups; call .toString() if looking up by String.
