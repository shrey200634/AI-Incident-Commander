# Builds every service into an image and uploads it to AWS ECR.
# Run from the project root:  .\scripts\push-images.ps1

$ErrorActionPreference = "Stop"

$REGION  = "ap-south-1"
$ACCOUNT = "060622564630"
$ECR     = "$ACCOUNT.dkr.ecr.$REGION.amazonaws.com"

# Label every image with the exact code version it was built from.
$TAG = (git rev-parse --short HEAD).Trim()
Write-Host "Building version $TAG" -ForegroundColor Cyan

# Give Docker a temporary password for the AWS registry (valid 12 hours).
aws ecr get-login-password --region $REGION | docker login --username AWS --password-stdin $ECR
if ($LASTEXITCODE -ne 0) { throw "Could not log in to ECR" }

$builds = @(
  @{ name = "api-gateway";          path = "Backend/api-gateway" },
  @{ name = "command-service";      path = "Backend/command-service" },
  @{ name = "query-service";        path = "Backend/query-service" },
  @{ name = "agent-service";        path = "Backend/agent-service" },
  @{ name = "notification-service"; path = "Backend/notification-service" },
  @{ name = "frontend";             path = "Frontend" },
  @{ name = "demo-target";          path = "demo-target" }
)

$n = 0
foreach ($b in $builds) {
  $n++
  $image = "$ECR/aic-$($b.name):$TAG"
  Write-Host ""
  Write-Host "[$n/7] Building $($b.name)" -ForegroundColor Yellow

  docker build -t $image $b.path
  if ($LASTEXITCODE -ne 0) { throw "BUILD FAILED for $($b.name)" }

  Write-Host "[$n/7] Uploading $($b.name)" -ForegroundColor Yellow
  docker push $image
  if ($LASTEXITCODE -ne 0) { throw "UPLOAD FAILED for $($b.name)" }
}

Write-Host ""
Write-Host "All seven images uploaded. Version tag: $TAG" -ForegroundColor Green
Write-Host "Write this tag down - the server needs it." -ForegroundColor Green
