param([string]$Root=$PSScriptRoot)
$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$lock=Get-Content "$Root\pack-lock-draft.json" -Raw | ConvertFrom-Json
$audit=Get-Content "$Root\download-audit.json" -Raw | ConvertFrom-Json
if($lock.errors.Count -or @($audit|Where-Object status -ne 'verified').Count){throw 'unresolved files'}
$names=@('轻量流畅版','标准探索版','光影沉浸版')
$tiers=@('light','standard','immersive')
$summaries=@('轻量性能、语音、动态照明及日常快捷操作','轻量版加地图、战斗信息、仓储操作与矿石微光','标准版加光影、连贯材质、角色动画与环境音效')
$folder="$Root\candidate-packs";New-Item -ItemType Directory -Force $folder|Out-Null
function ZipWrite($archive,$name,$body){
 $e=$archive.CreateEntry($name,[IO.Compression.CompressionLevel]::Optimal)
 $sw=[IO.StreamWriter]::new($e.Open(),[Text.UTF8Encoding]::new($false));$sw.Write($body);$sw.Dispose()
}
$pkgs=@()
for($i=0;$i -lt 3;$i++){
 if(!(Select-String -LiteralPath "$Root\resolver-$($tiers[$i]).log" -Pattern 'FABRIC_RESOLVER_PASS' -Quiet)){throw 'dependency resolution missing'}
 $entries=@($lock.baseline)+@($lock.modules | Where-Object {$_.level -le $i} | ForEach-Object {$_.entry})
 if(($entries.path|Sort-Object -Unique).Count -ne $entries.Count){throw 'path collision'}
 foreach($e in $entries){
  $f=Join-Path "$Root\verified-files" (Split-Path $e.path -Leaf)
  if((Get-FileHash -Algorithm SHA512 -LiteralPath $f).Hash.ToLower() -ne $e.hashes.sha512){throw "hash mismatch: $f"}
 }
 $file="wasteland-fabric-26.4.1-$($tiers[$i])-v2-review.mrpack"
 $fn=Join-Path $folder $file
 $name="废土复兴 · $($names[$i])（联测候选）"
 $index=[ordered]@{formatVersion=1;game='minecraft';versionId="26.4.1-$($tiers[$i])-v2-review";name=$name;summary=$summaries[$i];files=$entries;dependencies=[ordered]@{minecraft='26.4.1';'fabric-loader'='0.20.1'}}
 $archive=[IO.Compression.ZipFile]::Open($fn,[IO.Compression.ZipArchiveMode]::Create)
 ZipWrite $archive 'modrinth.index.json' ($index|ConvertTo-Json -Depth 16)
 $doc=@"
废土复兴 · $($names[$i]) · 联测候选，非正式发布
Minecraft Java 26.4.1 / Java 25 / Fabric Loader 0.20.1
请使用支持 .mrpack 的启动器（HMCL、Prism、Modrinth App 等）导入为新的独立实例；不要覆盖原有实例的配置或地图数据。
服务器原版 26.4.1 仍能直接游玩。本包不需要修改 Paper 服务器。
连接地址向服主索取；V 设置近距语音；F 可将火把移至副手；动态光不改变真实刷怪规则。
标准/沉浸版：地图 Y 设置、U 路标；关闭实体雷达、洞穴地图和地图传送；仅探索已访问区块。旧死亡点不重复显示。
沉浸版：默认关闭光影，先确认普通游戏流畅后再启用低档光影。若不适，先关闭光影与声音增强。
验证：官方 CDN 31 项已校验 SHA1/SHA512，真实 Fabric Loader 三档依赖解析已通过；尚未图形联测，勿视作正式发布。
问题排查：Mod Menu 为 RC、语音和 Sound Physics 为 Beta；若遇异常先使用轻量版或原版，保留原本 v1 整合包作为回退。
"@
 ZipWrite $archive 'overrides/README-WASTELAND.txt' $doc
 # New independent profile defaults only. Do not ship account identifiers, saves, server lists or cached map data.
 $lambMode=if($i -eq 0){'fast'}else{'fancy'}
 ZipWrite $archive 'overrides/config/lambdynlights.toml' ('mode = "'+$lambMode+'"'+"`n"+'chunk_rebuild_scheduler = "culling"'+"`n")
 if($i -ge 1){
  ZipWrite $archive 'overrides/config/xaero/minimap/profiles/default.cfg' @"
profile_name = Default
display_radar = false
minimap_cave_mode_allowed = false
minimap_slime_chunks = false
tracked_players_on_minimap = false
tracked_players_in_world = false
waypoint_teleport_cross_dimension = false
old_deathpoints = false
delete_reached_deathpoints = true
minimap_shape = 0
"@
  ZipWrite $archive 'overrides/config/xaero/world-map/profiles/default.cfg' @"
profile_name = Default
cave_mode_allowed = false
display_minimap_radar = false
display_tracked_players = false
map_teleport_allowed = false
"@
  ZipWrite $archive 'overrides/options.txt' ('lang:zh_cn'+"`n"+'resourcePacks:["vanilla","file/Subtly Glowing Ores 1.21.9.zip"]'+"`n")
 }
 if($i -eq 2){ZipWrite $archive 'overrides/config/iris.properties' "enableShaders=false`nshaderPack=ComplementaryReimagined_r5.10.1.zip`n"}
 $archive.Dispose()
 $zip=[IO.Compression.ZipFile]::OpenRead($fn)
 $sr=[IO.StreamReader]::new($zip.GetEntry('modrinth.index.json').Open());$idx=$sr.ReadToEnd()|ConvertFrom-Json;$sr.Dispose()
 if($idx.files.Count -ne $entries.Count -or @($zip.Entries|Where-Object {$_.Name -match '\.(jar|zip)$'}).Count){throw 'archive verification failed'}
 $zip.Dispose()
 $pkgs+=[ordered]@{tier=$tiers[$i];title=$names[$i];file=$file;version=$index.versionId;files=$entries.Count;mods=@($entries|Where-Object {$_.path.StartsWith('mods/')}).Count;resourcepacks=@($entries|Where-Object {$_.path.StartsWith('resourcepacks/')}).Count;shaderpacks=@($entries|Where-Object {$_.path.StartsWith('shaderpacks/')}).Count;download_bytes=($entries|Measure-Object -Property fileSize -Sum).Sum;size=(Get-Item -LiteralPath $fn).Length;sha256=(Get-FileHash -LiteralPath $fn -Algorithm SHA256).Hash.ToLower();sha1=(Get-FileHash -LiteralPath $fn -Algorithm SHA1).Hash.ToLower();status='review-only dependency-verified, pending graphical QA'}
}
$manifest=[ordered]@{schema='wasteland-client-packs-v2';minecraft=$lock.minecraft;fabric_loader=$lock.loader;java=25;official_downloads_only=$true;bundles_jars=$false;verification='31/31 archive SHA1/SHA512 verified; real Fabric 0.20.1 dependency resolution passed 3/3; graphical launch and actual server UI smoke test pending';packs=$pkgs;baseline=$lock.baseline;modules=$lock.modules}
[IO.File]::WriteAllText("$folder\client-packs-v2-lock.json",($manifest|ConvertTo-Json -Depth 20),[Text.UTF8Encoding]::new($false))
[IO.File]::WriteAllLines("$folder\SHA256SUMS-v2.txt",@($pkgs|ForEach-Object {$_.sha256+'  '+$_.file}),[Text.UTF8Encoding]::new($false))
$pkgs|Format-Table tier,files,mods,resourcepacks,shaderpacks,download_bytes,size,sha256
