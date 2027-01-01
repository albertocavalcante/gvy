<!-- profile: STANDARD_MARKDOWN -->
Jenkins Step

```groovy
deployRelease(
    service: String,
    cluster: String,
    optFirst: String = alpha,
    optSecond: int = 30,
    optThird: boolean = false,
    // +6 optional parameters
)
```

> **Deprecated** (since 3.0): Legacy step. Use `deployV2` instead.

---

Deploys a release artifact to the target cluster.

**Parameters**
- `service` (`String`) *(required)* — Target service
- `cluster` (`String`) *(required)* — Cluster name
- `optFirst` (`String = alpha`) — First optional
- `optSecond` (`int = 30`) — Timeout seconds
- `optThird` (`boolean = false`) — Dry run flag
*+6 more parameters*

*deploy-plugin · [Documentation](https://www.jenkins.io/doc/pipeline/steps/deploy-plugin/)*

<!-- profile: VSCODE_RICH -->
<span style="color:var(--vscode-badge-foreground);background-color:var(--vscode-badge-background);display:inline-block;border-radius:3px;">&nbsp;Jenkins Step&nbsp;</span>

```groovy
deployRelease(
    service: String,
    cluster: String,
    optFirst: String = alpha,
    optSecond: int = 30,
    optThird: boolean = false,
    // +6 optional parameters
)
```

> **<span style="color:var(--vscode-editorWarning-foreground);">Deprecated</span>** (since 3.0): Legacy step. Use `deployV2` instead.

---

Deploys a release artifact to the target cluster.

**Parameters**
- `service` (`String`) *(required)* — Target service
- `cluster` (`String`) *(required)* — Cluster name
- `optFirst` (`String = alpha`) — First optional
- `optSecond` (`int = 30`) — Timeout seconds
- `optThird` (`boolean = false`) — Dry run flag
*+6 more parameters*

*deploy-plugin · [Documentation](https://www.jenkins.io/doc/pipeline/steps/deploy-plugin/)*

<!-- profile: PLAIN_TEXT -->
Jenkins Step

deployRelease(
    service: String,
    cluster: String,
    optFirst: String = alpha,
    optSecond: int = 30,
    optThird: boolean = false,
    // +6 optional parameters
)

Deprecated (since 3.0): Legacy step. Use deployV2 instead.

Deploys a release artifact to the target cluster.

Parameters:
- service (String) (required) - Target service
- cluster (String) (required) - Cluster name
- optFirst (String = alpha) - First optional
- optSecond (int = 30) - Timeout seconds
- optThird (boolean = false) - Dry run flag
+6 more parameters

deploy-plugin · Documentation (https://www.jenkins.io/doc/pipeline/steps/deploy-plugin/)
