param(
    [switch]$Live,
    [string]$MavenRepository = (Join-Path $env:USERPROFILE '.m2/repository')
)

$ErrorActionPreference = 'Stop'
$projectRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../..'))
Push-Location -LiteralPath $projectRoot
try {
    $revision = & git rev-parse HEAD
    if ($LASTEXITCODE -ne 0) { throw '无法取得当前代码提交' }
    $arguments = @(
        "-Dmaven.repo.local=$MavenRepository", '-pl', 'ray-agent-runtime', '-am',
        '-Dtest=Cmrc2018AblationEvaluationTest', '-Dsurefire.failIfNoSpecifiedTests=false',
        '-Drag.eval.cmrc=true', "-Drag.eval.revision=$revision"
    )
    if ($Live) {
        $arguments += '-Drag.eval.cmrc.live=true'
    }
    & mvn @arguments test
    if ($LASTEXITCODE -ne 0) { throw 'CMRC 2018 消融评测运行失败，请检查 Maven 输出与 Embedding API 配置' }
    Write-Output "报告 $projectRoot/ray-agent-runtime/target/evaluation/cmrc2018-ablation.md"
} finally {
    Pop-Location
}
