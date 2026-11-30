-- Prepare an import without changing the active game or its storage.
local M={}
local function digest(s)
  return type(s)=='string' and #s==64 and not s:find('[^0-9a-f]')
end

function M.run(document,vm,system,options)
  local json=options.modules('runtime/majiro_json.lua')
  local bundle=json.decode(document,4*1024*1024)
  assert(type(bundle)=='table' and bundle.format=='MajiroWindowsSaveImport'
    and bundle.schema==1,'请选择电脑端准备的 .mjimport 文件')
  assert(digest(bundle.exe_sha256) and type(bundle.scripts)=='table',
    '导入文件缺少 Windows 游戏版本')
  local function decode(hex)
    assert(type(hex)=='string' and #hex%2==0 and not hex:find('[^0-9a-f]'),
      '导入文件包含无效数据')
    return (hex:gsub('..',function(pair)return string.char(tonumber(pair,16))end))
  end
  local function descriptor(kind,hex)
    if hex==nil then return nil end
    assert(type(hex)=='string' and #hex>0 and #hex<=2*1024*1024,'存档文件大小超出限制')
    local data,sha=options.windows_save_descriptor(kind,decode(hex))
    -- The readmark descriptor expands native bitsets into line numbers.
    local result=json.decode(data,4*1024*1024,kind=='readmarks' and 400000 or nil)
    result.source_sha256=sha
    return result
  end
  local story=descriptor('story',bundle.story)
  local global=descriptor('system',bundle.system)
  local marks=descriptor('readmarks',bundle.readmarks)
  assert(story or global or marks,'导入文件没有包含存档')
  local manifest={schema=1,source_identity=options.source_identity,
    native_exe_sha256=bundle.exe_sha256,restore_kind='native_story',scripts={},
    save_sha256=story and story.source_sha256,
    system_save_sha256=global and global.source_sha256,
    readmarks_sha256=marks and marks.source_sha256}
  local verified={}
  local function verify(name)
    local key=name:lower()
    if verified[key]then return verified[key]end
    local expected=bundle.scripts[key]
    assert(digest(expected),'导入文件缺少脚本版本：'..name)
    local script=vm.loader(name)
    assert(script.source_sha256==expected,'存档脚本版本不同：'..name)
    local canonical=script.name:lower()
    assert(bundle.scripts[canonical]==expected,'无法核对脚本名称：'..name)
    manifest.scripts[canonical]={sha256=expected,version_identity=manifest.source_identity}
    verified[key]=script
    return script
  end
  verify('start.mjo')
  for _,record in ipairs(vm:export_state().scripts)do verify(record.name)end
  for _,frame in ipairs(story and story.frames or {})do
    local name=options.native_decode_bytes(decode(frame.script_bytes_hex))
    verify(name)
  end
  for _,record in ipairs(marks and marks.records or {})do
    verify(options.native_decode_bytes(decode(record.script_bytes_hex)))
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
  manifest.verified_same_script_version=true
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
