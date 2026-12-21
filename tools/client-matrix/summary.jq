# SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
# SPDX-License-Identifier: Apache-2.0

# Every shared capability receives a verdict even if a client never produced a receipt.
def client_rows($client; $rows):
  [ $scenario[0].projects[] as $project
    | (["startup"] + ($scenario[0].checks | keys_unsorted) + ["shutdown"])[] as $capability
    | (($rows | map(select(.project == $project.id and .capability == $capability)) | first)
      // {project: $project.id, capability: $capability, status: "blocked", detail: "No client receipt for this check"})
    | . + {client: $client} ];

def lifecycle_status($value):
  if $value == true then "pass" elif $value == false then "fail" else "blocked" end;

(($vscode[0].rows // []) + [
  ($vscode[0].results // [])[]
  | {project, capability: "startup", status: lifecycle_status(.lifecycle.started), detail: .lifecycle.startupTrace},
    {project, capability: "shutdown", status: lifecycle_status(.lifecycle.graceful), detail: .lifecycle.shutdownTrace}
]) as $vscode_rows
| client_rows("neovim"; $neovim[0]) + client_rows("vscode"; $vscode_rows)
