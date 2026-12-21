-- SPDX-FileCopyrightText: Alberto Cavalcante and the gvy contributors
-- SPDX-License-Identifier: Apache-2.0

-- Run via nvim --headless -u NONE -i NONE -l run.lua (see README).
-- Use the real Neovim LSP client; all changes stay in memory.
local function required_env(name)
  return assert(vim.env[name], name .. ' must be set')
end

local scenario = vim.json.decode(table.concat(vim.fn.readfile(required_env('GVY_SCENARIO')), '\n'))
local root = required_env('GVY_WORKSPACES')
local jar = required_env('GVY_JAR')
local output = required_env('GVY_RESULTS')
local server_home = required_env('GVY_SERVER_HOME')
vim.lsp.log.set_level('debug')
local rows = {}
local timeout = 15000

local function record(project, capability, ok, detail)
  rows[#rows + 1] = {
    project = project,
    capability = capability,
    status = ok and 'pass' or 'fail',
    detail = detail,
  }
  print(project .. ' ' .. capability .. ': ' .. rows[#rows].status)
end

local function check(project, capability, fn)
  local ok, result = pcall(fn)
  record(project, capability, ok, ok and result or tostring(result))
end

local function same_position(a, b)
  return a.line == b.line and a.character == b.character
end

local function contains_position(range, position)
  local start, finish = range.start, range['end']
  local function less(a, b)
    return a.line < b.line or (a.line == b.line and a.character < b.character)
  end
  return not less(position, start) and less(position, finish)
end

local function read_lines(buf)
  return vim.api.nvim_buf_get_lines(buf, 0, -1, false)
end

local function run_case(case)
  local dir = root .. '/' .. case.id
  local path = dir .. '/' .. case.file
  local buf = vim.fn.bufadd(path)
  vim.fn.bufload(buf)
  vim.api.nvim_set_current_buf(buf)
  vim.bo[buf].filetype = 'groovy'
  local original = read_lines(buf)
  local uri = vim.uri_from_bufnr(buf)
  local capabilities = vim.lsp.protocol.make_client_capabilities()
  capabilities.general.positionEncodings = { 'utf-16' }
  capabilities.workspace.applyEdit = false
  local exit_status
  local id = assert(vim.lsp.start({
    name = 'gvy-matrix',
    cmd = { 'java', '-Xmx1g', '-Duser.home=' .. server_home, '-jar', jar, '--trust-from-client' },
    root_dir = dir,
    detached = false,
    exit_timeout = 5000,
    capabilities = capabilities,
    init_options = { authority = { execution = 'denied' } },
    on_exit = function(code, signal) exit_status = { code = code, signal = signal } end,
    handlers = {
      ['workspace/applyEdit'] = function()
        return { applied = false, failureReason = 'unsolicited edits are not authorized by the matrix' }
      end,
    },
  }, { bufnr = buf, reuse_client = function() return false end }), 'server failed to start')
  local client = assert(vim.lsp.get_client_by_id(id))
  local function request(method, params)
    local response, err = client:request_sync(method, params, timeout, buf)
    assert(response, 'request failed: ' .. vim.inspect(err))
    assert(not response.err, vim.inspect(response.err))
    return response.result
  end
  local function params(position)
    return { textDocument = { uri = uri }, position = position or case.position }
  end
  local function restore()
    vim.api.nvim_buf_set_lines(buf, 0, -1, false, original)
  end
  local function point_assertions()
    check(case.id, 'hover', function()
      local result = request('textDocument/hover', params())
      assert(result and result.contents, 'missing hover content')
      local markdown = table.concat(vim.lsp.util.convert_input_to_markdown_lines(result.contents), '\n')
      assert(markdown:find(case.symbol, 1, true), vim.inspect(result))
      return result
    end)
    check(case.id, 'definition', function()
      local result = request('textDocument/definition', params())
      assert(result, 'missing definition')
      local locations = result.uri and { result } or result
      for _, loc in ipairs(locations) do
        local target = loc.targetUri or loc.uri
        local range = loc.targetSelectionRange or loc.range
        if target == uri and contains_position(range, case.declaration) then return result end
      end
      error(vim.inspect(result))
    end)
    check(case.id, 'references', function()
      local input = params()
      input.context = { includeDeclaration = true }
      local result = request('textDocument/references', input)
      assert(result, 'missing references')
      for _, occurrence in ipairs(case.occurrences) do
        local found = false
        for _, loc in ipairs(result) do
          if loc.uri == uri and same_position(loc.range.start, occurrence)
              and loc.range['end'].line == occurrence.line
              and loc.range['end'].character == occurrence.character + #case.symbol then
            found = true
          end
        end
        assert(found, 'missing occurrence ' .. vim.inspect(occurrence) .. ' in ' .. vim.inspect(result))
      end
      return result
    end)
    check(case.id, 'rename', function()
      local input = params()
      input.newName = case.newName
      local result = request('textDocument/rename', input)
      assert(result, 'missing workspace edit')
      local edits = {}
      for target, changes in pairs(result.changes or {}) do
        assert(target == uri, 'unexpected target ' .. target)
        vim.list_extend(edits, changes)
      end
      for _, change in ipairs(result.documentChanges or {}) do
        assert(not change.kind and change.textDocument and change.textDocument.uri == uri, 'unexpected document change')
        local version = change.textDocument.version
        assert(version == nil or version == vim.NIL or version == vim.lsp.util.buf_versions[buf], 'stale edit version')
        vim.list_extend(edits, change.edits)
      end
      assert(#edits == #case.occurrences, 'unexpected rename edit count: ' .. vim.inspect(edits))
      local function byte_index(position)
        return vim.str_byteindex(original[position.line + 1], 'utf-16', position.character)
      end
      for _, edit in ipairs(edits) do
        local first, last = edit.range.start, edit.range['end']
        assert(first.line == last.line and original[first.line + 1]:sub(byte_index(first) + 1, byte_index(last)) == case.symbol,
          'rename touches non-symbol text: ' .. vim.inspect(edit))
        assert(edit.newText == case.newName, 'incorrect replacement')
      end
      for _, occurrence in ipairs(case.occurrences) do
        local found = false
        for _, edit in ipairs(edits) do
          if same_position(edit.range.start, occurrence) then found = true end
        end
        assert(found, 'missing rename occurrence ' .. vim.inspect(occurrence) .. ' in ' .. vim.inspect(edits))
      end
      local expected = vim.deepcopy(original)
      local occurrences = vim.deepcopy(case.occurrences)
      table.sort(occurrences, function(a, b)
        if a.line == b.line then return a.character > b.character end
        return a.line > b.line
      end)
      for _, occurrence in ipairs(occurrences) do
        local byte = byte_index(occurrence)
        local n = occurrence.line + 1
        expected[n] = expected[n]:sub(1, byte) .. case.newName .. expected[n]:sub(byte + #case.symbol + 1)
      end
      vim.lsp.util.apply_workspace_edit(result, client.offset_encoding)
      local matches = vim.deep_equal(expected, read_lines(buf))
      restore()
      assert(matches, 'applied rename differs from expected text')
      return result
    end)
    restore()
  end
  local ready = vim.wait(timeout, function() return client.initialized end, 20)
  record(case.id, 'startup', ready, ready and client.server_info or 'initialize timeout')
  if ready then
    assert(client.offset_encoding == 'utf-16', 'server did not negotiate UTF-16')
    -- Wait for the first hover response to become available, bounded by timeout.
    -- Subsequent requests use the same attached client and document.
    local hover_ready = vim.wait(timeout, function()
      local response = client:request_sync('textDocument/hover', params(), 1000, buf)
      return response and not response.err and response.result ~= nil
    end, 100)
    if not hover_ready then print(case.id .. ': no hover response during readiness window') end
    point_assertions()
    check(case.id, 'formatting', function()
      local input = { textDocument = { uri = uri }, options = { tabSize = 4, insertSpaces = true } }
      local result = request('textDocument/formatting', input) or {}
      assert(type(result) == 'table', 'invalid formatting response')
      vim.lsp.util.apply_text_edits(result, buf, client.offset_encoding)
      local changed = not vim.deep_equal(original, read_lines(buf))
      assert(changed or not case.formatMustChange, 'expected formatting to change fixture')
      local formatted = read_lines(buf)
      assert(table.concat(formatted):gsub('%s', '') == table.concat(original):gsub('%s', ''),
        'formatting changed non-whitespace text in this scenario')
      local repeat_edits = request('textDocument/formatting', input) or {}
      assert(type(repeat_edits) == 'table', 'missing second formatting response')
      vim.lsp.util.apply_text_edits(repeat_edits, buf, client.offset_encoding)
      assert(vim.deep_equal(formatted, read_lines(buf)), 'formatting is not idempotent')
      return { changed = changed, edits = #result, repeatEdits = #repeat_edits }
    end)
    restore()
    check(case.id, 'diagnostics', function()
      local line = #original
      vim.api.nvim_buf_set_lines(buf, line, line, false, { 'def matrixBroken = (' })
      local matched
      local received = vim.wait(timeout, function()
        for _, diagnostic in ipairs(vim.diagnostic.get(buf)) do
          if diagnostic.severity == vim.diagnostic.severity.ERROR and diagnostic.lnum >= line
              and diagnostic.message:find("Unclosed '('", 1, true) then
            matched = diagnostic
            return true
          end
        end
        return false
      end, 50)
      assert(received, 'missing new syntax diagnostic; observed ' .. vim.inspect(vim.diagnostic.get(buf)))
      restore()
      assert(vim.wait(timeout, function()
        for _, diagnostic in ipairs(vim.diagnostic.get(buf)) do
          if diagnostic.lnum >= line and diagnostic.message == matched.message then return false end
        end
        return true
      end, 50), 'syntax diagnostic persisted after restoring source')
      return { line = matched.lnum, message = matched.message, severity = matched.severity }
    end)
    restore()
  else
    for _, capability in ipairs({ 'hover', 'definition', 'references', 'rename', 'formatting', 'diagnostics' }) do
      rows[#rows + 1] = { project = case.id, capability = capability, status = 'blocked', detail = 'initialization failed' }
    end
  end
  client:stop()
  local graceful = vim.wait(5000, function() return exit_status ~= nil end, 50)
  if not graceful then
    client:stop(true)
    assert(vim.wait(5000, function() return exit_status ~= nil end, 50), 'server did not stop')
  end
  record(case.id, 'shutdown', graceful and exit_status.code == 0 and exit_status.signal == 0, exit_status)
  vim.api.nvim_buf_delete(buf, { force = true })
end

for _, case in ipairs(scenario.projects) do
  local ok, err = pcall(run_case, case)
  if not ok then
    record(case.id, 'runner', false, tostring(err))
    vim.fn.writefile({ vim.json.encode(rows) }, output)
    error(err)
  end
end
vim.fn.writefile({ vim.json.encode(rows) }, output)
for _, row in ipairs(rows) do
  if row.status ~= 'pass' then vim.cmd('cquit 1') end
end
vim.cmd('qa!')
