// SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
// SPDX-License-Identifier: Apache-2.0

import { ClientProvider, requireClient } from "../../server/clientProvider";
import { toProtocolUri } from "../../server/uri";
import { RequestType } from "vscode-languageserver-protocol";

export interface DependencyInfo {
  name: string;
  version: string;
  scope: string;
  path: string;
  isTransitive: boolean;
}

export interface GetDependenciesParams {
  workspaceUri: string;
}

export interface DependenciesResult {
  dependencies: DependencyInfo[];
  buildTool: string;
}

const GetDependenciesRequest = new RequestType<
  GetDependenciesParams,
  DependenciesResult | null,
  void
>("groovy/workspace/dependencies");

export class DependencyService {
  constructor(private readonly getClient: ClientProvider) {}

  private get client() {
    return requireClient(this.getClient);
  }

  async getDependencies(
    workspaceUri: string,
  ): Promise<DependenciesResult | null> {
    return this.client.sendRequest(GetDependenciesRequest, {
      workspaceUri: toProtocolUri(workspaceUri),
    });
  }
}
