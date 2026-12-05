param(
    [Parameter(Mandatory = $true)]
    [decimal] $BudgetUsd,
    [ValidateNotNullOrEmpty()]
    [string] $BudgetDuration = '30d',
    [ValidateNotNullOrEmpty()]
    [string] $KeyAlias = 'errandloom-agent',
    [ValidateRange(1, 65535)]
    [int] $Port = 4000,
    [switch] $IncludeMemory
)

$ErrorActionPreference = 'Stop'
if ($BudgetUsd -le 0) {
    throw 'Бюджет рабочего ключа должен быть больше нуля.'
}
if ([string]::IsNullOrWhiteSpace($env:LITELLM_MASTER_KEY)) {
    throw 'Укажи переменную окружения LITELLM_MASTER_KEY для выпуска рабочего ключа.'
}

$base = "http://127.0.0.1:$Port"
$models = @('yandex-demo', 'yandex-flash')
if ($IncludeMemory) {
    $models += @('yandex-memory-doc', 'yandex-memory-query')
}
$body = [ordered]@{
    key_alias = $KeyAlias
    models = $models
    max_budget = $BudgetUsd
    budget_duration = $BudgetDuration
} | ConvertTo-Json -Compress

$request = @{
    Uri = "$base/key/generate"
    Method = 'Post'
    Headers = @{ Authorization = 'Bearer ' + $env:LITELLM_MASTER_KEY }
    ContentType = 'application/json'
    Body = $body
    TimeoutSec = 20
    MaximumRedirection = 0
}
try {
    $result = Invoke-RestMethod @request
} catch {
    throw 'LiteLLM не выпустил рабочий ключ. Проверь доступность прокси и его мастер-ключ.'
}
if ([string]::IsNullOrWhiteSpace($result.key)) {
    throw 'LiteLLM не вернул значение рабочего ключа.'
}

$env:ERRANDLOOM_LLM_ENDPOINT = "$base/v1/chat/completions"
$env:ERRANDLOOM_LLM_API_KEY = $result.key
'Рабочий ключ LiteLLM доступен в текущей сессии.'
