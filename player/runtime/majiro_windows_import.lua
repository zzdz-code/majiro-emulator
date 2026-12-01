-- Prepare an import without changing the active game or its storage.
local M={}
local function digest(s)
  return type(s)=='string' and #s==64 and not s:find('[^0-9a-f]')
end

local function decode(hex)
  assert(type(hex)=='string' and #hex%2==0 and not hex:find('[^0-9a-f]'),
    '导入文件包含无效数据')
  return (hex:gsub('..',function(pair)return string.char(tonumber(pair,16))end))
end

function M.run(documents,vm,system,options)
  local json=options.modules('runtime/majiro_json.lua')
  local bundle
  if documents.legacy then
    assert(not(documents.story or documents.system or documents.readmarks),
      '请单独选择旧版导入包')
    bundle=json.decode(documents.legacy,4*1024*1024)
    assert(type(bundle)=='table' and bundle.format=='MajiroWindowsSaveImport'
      and bundle.schema==1,'旧版导入包无效')
    assert(digest(bundle.exe_sha256) and type(bundle.scripts)=='table',
      '导入文件缺少 Windows 游戏版本')
  end
  local function descriptor(kind)
    local raw=documents[kind]
    if bundle and bundle[kind]~=nil then raw=decode(bundle[kind])end
    if raw==nil then return nil end
    assert(type(raw)=='string' and #raw>0 and #raw<=1024*1024,'存档文件大小超出限制')
    local data,sha=options.windows_save_descriptor(kind,raw)
    -- The readmark descriptor expands native bitsets into line numbers.
    local result=json.decode(data,4*1024*1024,kind=='readmarks' and 400000 or nil)
    result.source_sha256=sha
    return result
  end
  local story=descriptor('story')
  local global=descriptor('system')
  local marks=descriptor('readmarks')
  assert(story or global or marks,'导入文件没有包含存档')
  local manifest={schema=1,source_identity=options.source_identity,
    native_exe_sha256=bundle and bundle.exe_sha256,restore_kind='native_story',scripts={},
    save_sha256=story and story.source_sha256,
    system_save_sha256=global and global.source_sha256,
    readmarks_sha256=marks and marks.source_sha256}
  local verified={}
  local function verify(name)
    local key=name:lower()
    if verified[key]then return verified[key]end
    local script=vm.loader(name)
    local canonical=script.name:lower()
    if bundle then
      local expected=bundle.scripts[key]
      assert(digest(expected) and script.source_sha256==expected and bundle.scripts[canonical]==expected,
        '存档脚本版本不同：'..name)
    end
    manifest.scripts[canonical]={sha256=script.source_sha256,version_identity=manifest.source_identity}
    verified[key]=script
    return script
  end
  verify('start.mjo')
  for _,record in ipairs(vm:export_state().scripts)do verify(record.name)end
  for _,record in ipairs(story and story.script_requirements or {})do
    local name=options.native_decode_bytes(decode(record.script_bytes_hex))
    local script=verify(name)
    local positions={}
    for _,row in ipairs(script.code)do positions[row[1]]=true end
    for _,offset in ipairs(record.code_offsets)do
      assert(positions[offset],'存档位置与当前脚本不匹配：'..name)
    end
  end
  for _,record in ipairs(marks and marks.records or {})do
    local name=options.native_decode_bytes(decode(record.script_bytes_hex))
    assert(verify(name).line_count==record.line_count,'已读记录与当前脚本不匹配：'..name)
  end

  -- Resource handles are process local. Bind matching initialized globals
  -- to the assignment sites in the verified scripts, as in native restore.
  local scripts={}
  for _,script in pairs(verified)do scripts[#scripts+1]=script end
  table.sort(scripts,function(a,b)return a.name<b.name end)
  local assignments={}
  for _,script in ipairs(scripts)do
    for _,row in ipairs(script.code)do
      if row[2]==0x1b0 and math.floor(row[3]/32)%8==0 and not assignments[row[4]] then
        assignments[row[4]]={script=script.name,offset=row[1]}
      end
    end
  end
  manifest.resource_globals={}
  for _,row in ipairs(global and global.variables or {})do
    local hash=tonumber(row.hash,16)
    local current=vm.globals[0][hash]
    if row.native_type==0 and row.value>=65536 and type(current)=='number' and current~=row.value then
      local kind=system.state.sprites[current] and 'sprite' or system.state.pages[current] and 'page'
      if kind then
        local owner=assert(assignments[hash],'无法核对存档中的图像资源')
        manifest.resource_globals[#manifest.resource_globals+1]={
          hash=row.hash,script=owner.script,offset=owner.offset,kind=kind,
          native_value=row.value,current_value=current}
      end
    end
  end
  if bundle then manifest.verified_same_script_version=true
  else manifest.source_binding='native_file_layout' end
  if story then
    local plan=system.saves.plan_native_import(vm,story,manifest,global,marks)
    system.saves.import_native(vm,plan)
    if global or marks then
      local saved=pcall(system.saves.flush,vm,true)
      if not saved then return '剧情存档已载入，全局进度暂未写入' end
    end
    return (global or marks) and '已载入剧情存档并导入全局进度，可在游戏内保存新档'
      or '已载入剧情存档，可在游戏内保存新档'
  end
  system.saves.import_native_globals(vm,manifest,global,marks)
  return '已导入全局进度'
end
return M
