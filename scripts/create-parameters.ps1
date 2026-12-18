# Creates all 11 production parameters in AWS Systems Manager Parameter Store.
#   - 4 secrets are generated fresh here (never reused from your laptop)
#   - 6 values are read from your local .env
#   - DB_USERNAME is set to the new application database user
# Run from the project root:  .\scripts\create-parameters.ps1

$ErrorActionPreference = "Stop"
$REGION = "ap-south-1"

if (-not (Test-Path ".env")) { throw "No .env file found. Run this from the project root." }

# ---------- read .env ----------
$envMap = @{}
Get-Content ".env" | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith("#") -and $line.Contains("=")) {
        $parts = $line -split "=", 2
        $envMap[$parts[0].Trim()] = $parts[1].Trim().Trim('"').Trim("'")
    }
}

$needed = @("MYSQL_DATABASE","GEMINI_API_KEY","GROQ_API_KEY","MAIL_USERNAME","MAIL_PASSWORD","ALERT_EMAIL")
$missing = $needed | Where-Object { -not $envMap.ContainsKey($_) -or -not $envMap[$_] }
if ($missing) { throw "These are missing or empty in .env: $($missing -join ', ')" }

# ---------- generate the four production secrets ----------
function New-Secret {
    -join ((48..57) + (65..90) + (97..122) | Get-Random -Count 48 | ForEach-Object { [char]$_ })
}

$generated = @{
    "JWT_SECRET"          = New-Secret
    "MYSQL_ROOT_PASSWORD" = New-Secret
    "DB_PASSWORD"         = New-Secret
    "ADMIN_PASSWORD"      = New-Secret
}

# ---------- the full set ----------
$params = [ordered]@{
    "JWT_SECRET"          = $generated["JWT_SECRET"]
    "MYSQL_ROOT_PASSWORD" = $generated["MYSQL_ROOT_PASSWORD"]
    "DB_PASSWORD"         = $generated["DB_PASSWORD"]
    "ADMIN_PASSWORD"      = $generated["ADMIN_PASSWORD"]
    "DB_USERNAME"         = "aic_app"
    "MYSQL_DATABASE"      = $envMap["MYSQL_DATABASE"]
    "GEMINI_API_KEY"      = $envMap["GEMINI_API_KEY"]
    "GROQ_API_KEY"        = $envMap["GROQ_API_KEY"]
    "MAIL_USERNAME"       = $envMap["MAIL_USERNAME"]
    "MAIL_PASSWORD"       = $envMap["MAIL_PASSWORD"]
    "ALERT_EMAIL"         = $envMap["ALERT_EMAIL"]
}

foreach ($name in $params.Keys) {
    $path = "/aic/prod/$name"
    Write-Host "Creating $path" -ForegroundColor Yellow
    aws ssm put-parameter --name $path --value $params[$name] `
        --type SecureString --overwrite --region $REGION | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "Failed to create $path" }
}

# ---------- keep a local copy of the generated secrets ----------
$outFile = "prod-secrets.local.txt"
$lines = @("# Production secrets generated $(Get-Date -Format 'yyyy-MM-dd HH:mm')",
           "# Keep this file private. It is ignored by git.",
           "# ADMIN_PASSWORD is how you log in to the deployed app (username: admin).")
foreach ($k in $generated.Keys) { $lines += "$k=$($generated[$k])" }
$lines | Set-Content $outFile -Encoding UTF8

if (-not (Select-String -Path ".gitignore" -Pattern "prod-secrets.local.txt" -Quiet -ErrorAction SilentlyContinue)) {
    Add-Content ".gitignore" "`nprod-secrets.local.txt"
}

Write-Host ""
Write-Host "All 11 parameters created." -ForegroundColor Green
Write-Host "The 4 generated secrets are saved in $outFile - keep it safe." -ForegroundColor Green
Write-Host ""
aws ssm get-parameters-by-path --path /aic/prod/ --region $REGION `
    --query "Parameters[].Name" --output table