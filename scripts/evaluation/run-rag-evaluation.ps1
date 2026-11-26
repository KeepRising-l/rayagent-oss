param(
    [ValidateSet('dev', 'holdout', 'all')][string]$Split = 'holdout',
    [switch]$Live,
    [switch]$LocalRelay,
    [ValidateRange(1, 10)][int]$LiveLimit = 4,
    [ValidatePattern('^[a-z0-9-]+$')][string]$CaseId,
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
        '-Dtest=RagBaselineEvaluationTest', '-Dsurefire.failIfNoSpecifiedTests=false',
        '-Drag.eval=true', "-Drag.eval.split=$Split", "-Drag.eval.revision=$revision"
    )
    if ($CaseId) { $arguments += "-Drag.eval.caseId=$CaseId" }
    if ($LocalRelay -and -not $Live) { throw 'LocalRelay 需要配合 Live 使用' }
    if ($Live) {
        foreach ($name in @('RAY_EVAL_BASE_URL', 'RAY_EVAL_API_KEY', 'RAY_EVAL_MODEL')) {
            if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable($name))) {
                throw "真实模型评测缺少环境变量 $name"
            }
        }
        $arguments += @('-Drag.eval.live=true', "-Drag.eval.liveLimit=$LiveLimit")
        if ($LocalRelay) { $arguments += '-Drag.eval.localRelay=true' }
    }
    & mvn @arguments test
    if ($LASTEXITCODE -ne 0) { throw '评测运行失败，请检查 Maven 输出' }
    $mode = if ($Live) { 'live' } else { 'offline' }
    $reportPart = if ($CaseId) { "case-$CaseId" } else { $Split }
    Write-Output "报告 $projectRoot/ray-agent-runtime/target/evaluation/rag-$reportPart-$mode.md"
} finally {
    Pop-Location
}
