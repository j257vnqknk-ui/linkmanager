// Azure side of the Ivalua supplier integration:
//   Service Bus (broker landing zone for the canonical events), Logic Apps Standard (Dynamics subscriber),
//   cross-reference table, monitoring. BTP/CPI owns the end-to-end flow; Azure only connects Dynamics.
//
// Deploy:
//   az deployment group create -g <rg> -f azure/infra/main.bicep -p prefix=supint env=dev d365BaseUrl=https://<env>.operations.dynamics.com

targetScope = 'resourceGroup'

@description('Short name prefix for all resources (lowercase letters/digits).')
@minLength(3)
@maxLength(10)
param prefix string

@allowed(['dev', 'tst', 'acc', 'prd'])
param env string = 'dev'

param location string = resourceGroup().location

@description('Dynamics 365 Finance & Operations base URL, e.g. https://contoso.operations.dynamics.com')
param d365BaseUrl string

@description('Premium is recommended for production (private endpoints, predictable latency). Standard is the minimum: topics and duplicate detection need it.')
@allowed(['Standard', 'Premium'])
param serviceBusSku string = 'Standard'

@description('Delivery attempts before a SupplierChanged message is dead-lettered for the Dynamics subscriber.')
param maxDeliveryCount int = 5

var baseName = '${prefix}-${env}'
var compactName = toLower(replace('${prefix}${env}', '-', ''))
var supplierChangedTopic = 'supplier-changed'
var statusTopic = 'supplier-erp-status'
var vendorEventsQueue = 'd365-vendor-events'
var xrefTableName = 'SupplierXref'

// Built-in role definition ids
var roleServiceBusDataReceiver = '4f6d3b9b-027b-4f4c-9142-0e5a2a2247e0'
var roleServiceBusDataSender = '69a216fc-b8fb-44d8-bc22-1f3c2cd27a39'
var roleStorageTableDataContributor = '0a9a7e1f-b9d0-4cc4-a60d-0319b160aaa3'

// ------------------------------------------------------------------------------------------------
// Monitoring
// ------------------------------------------------------------------------------------------------
resource logAnalytics 'Microsoft.OperationalInsights/workspaces@2022-10-01' = {
  name: '${baseName}-log'
  location: location
  properties: {
    sku: { name: 'PerGB2018' }
    retentionInDays: 90
  }
}

resource appInsights 'Microsoft.Insights/components@2020-02-02' = {
  name: '${baseName}-appi'
  location: location
  kind: 'web'
  properties: {
    Application_Type: 'web'
    WorkspaceResourceId: logAnalytics.id
  }
}

// ------------------------------------------------------------------------------------------------
// Service Bus: canonical event topics
// ------------------------------------------------------------------------------------------------
resource serviceBus 'Microsoft.ServiceBus/namespaces@2022-10-01-preview' = {
  name: '${baseName}-sb'
  location: location
  sku: { name: serviceBusSku, tier: serviceBusSku }
  properties: {
    minimumTlsVersion: '1.2'
    // CPI's AMQP adapter and the D365 business-event endpoint authenticate with SAS,
    // so local auth stays enabled, but only through the entity-scoped rules below.
    disableLocalAuth: false
  }
}

resource supplierChanged 'Microsoft.ServiceBus/namespaces/topics@2022-10-01-preview' = {
  parent: serviceBus
  name: supplierChangedTopic
  properties: {
    requiresDuplicateDetection: true // MessageId = <supplierId>-v<version>
    duplicateDetectionHistoryTimeWindow: 'P1D'
    defaultMessageTimeToLive: 'P14D'
    supportOrdering: true
  }
}

resource d365Subscription 'Microsoft.ServiceBus/namespaces/topics/subscriptions@2022-10-01-preview' = {
  parent: supplierChanged
  name: 'd365fo'
  properties: {
    lockDuration: 'PT5M'
    maxDeliveryCount: maxDeliveryCount
    deadLetteringOnMessageExpiration: true
    deadLetteringOnFilterEvaluationExceptions: true
  }
}

resource d365Filter 'Microsoft.ServiceBus/namespaces/topics/subscriptions/rules@2022-10-01-preview' = {
  parent: d365Subscription
  name: 'OnlyD365Targets'
  properties: {
    filterType: 'SqlFilter'
    sqlFilter: { sqlExpression: 'targetSystems LIKE \'%,D365FO,%\'' }
  }
}

// Subscription consumed by the CPI ECC subscriber iFlow (AMQP adapter).
resource eccSubscription 'Microsoft.ServiceBus/namespaces/topics/subscriptions@2022-10-01-preview' = {
  parent: supplierChanged
  name: 'ecc'
  properties: {
    lockDuration: 'PT5M'
    maxDeliveryCount: maxDeliveryCount
    deadLetteringOnMessageExpiration: true
    deadLetteringOnFilterEvaluationExceptions: true
  }
}

resource eccFilter 'Microsoft.ServiceBus/namespaces/topics/subscriptions/rules@2022-10-01-preview' = {
  parent: eccSubscription
  name: 'OnlyEccTargets'
  properties: {
    filterType: 'SqlFilter'
    sqlFilter: { sqlExpression: 'targetSystems LIKE \'%,ECC,%\'' }
  }
}

resource statusTopicRes 'Microsoft.ServiceBus/namespaces/topics@2022-10-01-preview' = {
  parent: serviceBus
  name: statusTopic
  properties: {
    requiresDuplicateDetection: true
    duplicateDetectionHistoryTimeWindow: 'P1D'
    defaultMessageTimeToLive: 'P14D'
  }
}

// Subscription consumed by the CPI write-back iFlow (status -> Ivalua).
resource ivaluaWritebackSubscription 'Microsoft.ServiceBus/namespaces/topics/subscriptions@2022-10-01-preview' = {
  parent: statusTopicRes
  name: 'cpi-ivalua-writeback'
  properties: {
    lockDuration: 'PT5M'
    maxDeliveryCount: maxDeliveryCount
    deadLetteringOnMessageExpiration: true
  }
}

// D365 F&O business events endpoint (vendor data events) -> change monitor workflow.
resource vendorEvents 'Microsoft.ServiceBus/namespaces/queues@2022-10-01-preview' = {
  parent: serviceBus
  name: vendorEventsQueue
  properties: {
    lockDuration: 'PT1M'
    maxDeliveryCount: maxDeliveryCount
    deadLetteringOnMessageExpiration: true
    defaultMessageTimeToLive: 'P7D'
  }
}

// Least-privilege SAS rules for the non-Entra clients.
resource cpiSend 'Microsoft.ServiceBus/namespaces/topics/authorizationRules@2022-10-01-preview' = {
  parent: supplierChanged
  name: 'cpi-send'
  properties: { rights: ['Send'] }
}

resource cpiListenChanged 'Microsoft.ServiceBus/namespaces/topics/authorizationRules@2022-10-01-preview' = {
  parent: supplierChanged
  name: 'cpi-listen'
  properties: { rights: ['Listen'] }
}

resource cpiStatus 'Microsoft.ServiceBus/namespaces/topics/authorizationRules@2022-10-01-preview' = {
  parent: statusTopicRes
  name: 'cpi-send-listen'
  properties: { rights: ['Send', 'Listen'] }
}

resource d365Send 'Microsoft.ServiceBus/namespaces/queues/authorizationRules@2022-10-01-preview' = {
  parent: vendorEvents
  name: 'd365-business-events-send'
  properties: { rights: ['Send'] }
}

// ------------------------------------------------------------------------------------------------
// Storage: Logic App runtime + cross-reference table (Entra-only, no shared keys)
// ------------------------------------------------------------------------------------------------
resource runtimeStorage 'Microsoft.Storage/storageAccounts@2023-05-01' = {
  name: take('${compactName}rt${uniqueString(resourceGroup().id)}', 24)
  location: location
  sku: { name: 'Standard_LRS' }
  kind: 'StorageV2'
  properties: {
    minimumTlsVersion: 'TLS1_2'
    allowBlobPublicAccess: false
    supportsHttpsTrafficOnly: true
  }
}

resource xrefStorage 'Microsoft.Storage/storageAccounts@2023-05-01' = {
  name: take('${compactName}xr${uniqueString(resourceGroup().id)}', 24)
  location: location
  sku: { name: 'Standard_ZRS' }
  kind: 'StorageV2'
  properties: {
    minimumTlsVersion: 'TLS1_2'
    allowBlobPublicAccess: false
    allowSharedKeyAccess: false
    supportsHttpsTrafficOnly: true
  }
}

resource xrefTableService 'Microsoft.Storage/storageAccounts/tableServices@2023-05-01' = {
  parent: xrefStorage
  name: 'default'
}

resource xrefTable 'Microsoft.Storage/storageAccounts/tableServices/tables@2023-05-01' = {
  parent: xrefTableService
  name: xrefTableName
}

// ------------------------------------------------------------------------------------------------
// Logic Apps Standard
// ------------------------------------------------------------------------------------------------
resource plan 'Microsoft.Web/serverfarms@2023-12-01' = {
  name: '${baseName}-asp'
  location: location
  sku: { name: 'WS1', tier: 'WorkflowStandard' }
  kind: 'elastic'
  properties: { maximumElasticWorkerCount: 5 }
}

// The table endpoint ends with '/'; the workflows append '/<table>', so strip it.
var xrefTableEndpoint = substring(xrefStorage.properties.primaryEndpoints.table, 0, length(xrefStorage.properties.primaryEndpoints.table) - 1)
var runtimeStorageConnection = 'DefaultEndpointsProtocol=https;AccountName=${runtimeStorage.name};AccountKey=${runtimeStorage.listKeys().keys[0].value};EndpointSuffix=${environment().suffixes.storage}'

resource logicApp 'Microsoft.Web/sites@2023-12-01' = {
  name: '${baseName}-logic'
  location: location
  kind: 'functionapp,workflowapp'
  identity: { type: 'SystemAssigned' }
  properties: {
    serverFarmId: plan.id
    httpsOnly: true
    siteConfig: {
      netFrameworkVersion: 'v6.0'
      ftpsState: 'Disabled'
      minTlsVersion: '1.2'
      appSettings: [
        { name: 'APP_KIND', value: 'workflowApp' }
        { name: 'FUNCTIONS_EXTENSION_VERSION', value: '~4' }
        { name: 'FUNCTIONS_WORKER_RUNTIME', value: 'dotnet' }
        { name: 'AzureFunctionsJobHost__extensionBundle__id', value: 'Microsoft.Azure.Functions.ExtensionBundle.Workflows' }
        { name: 'AzureFunctionsJobHost__extensionBundle__version', value: '[1.*, 2.0.0)' }
        { name: 'AzureWebJobsStorage', value: runtimeStorageConnection }
        { name: 'WEBSITE_CONTENTAZUREFILECONNECTIONSTRING', value: runtimeStorageConnection }
        { name: 'WEBSITE_CONTENTSHARE', value: toLower('${baseName}-logic') }
        { name: 'APPLICATIONINSIGHTS_CONNECTION_STRING', value: appInsights.properties.ConnectionString }
        { name: 'serviceBus_fullyQualifiedNamespace', value: '${serviceBus.name}.servicebus.windows.net' }
        { name: 'D365_BASE_URL', value: d365BaseUrl }
        { name: 'XREF_TABLE_ENDPOINT', value: xrefTableEndpoint }
        { name: 'XREF_TABLE_NAME', value: xrefTableName }
        { name: 'SB_SUPPLIER_CHANGED_TOPIC', value: supplierChangedTopic }
        { name: 'SB_D365_SUBSCRIPTION', value: d365Subscription.name }
        { name: 'SB_STATUS_TOPIC', value: statusTopic }
        { name: 'SB_VENDOR_EVENTS_QUEUE', value: vendorEventsQueue }
        { name: 'SB_MAX_DELIVERY_COUNT', value: string(maxDeliveryCount) }
        { name: 'ECHO_SUPPRESSION_MINUTES', value: '10' }
      ]
    }
  }
}

// ------------------------------------------------------------------------------------------------
// RBAC for the Logic App managed identity (no secrets in the workflows)
// ------------------------------------------------------------------------------------------------
resource sbReceiver 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: serviceBus
  name: guid(serviceBus.id, logicApp.id, roleServiceBusDataReceiver)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', roleServiceBusDataReceiver)
    principalId: logicApp.identity.principalId
    principalType: 'ServicePrincipal'
  }
}

resource sbSender 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: statusTopicRes
  name: guid(statusTopicRes.id, logicApp.id, roleServiceBusDataSender)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', roleServiceBusDataSender)
    principalId: logicApp.identity.principalId
    principalType: 'ServicePrincipal'
  }
}

resource xrefContributor 'Microsoft.Authorization/roleAssignments@2022-04-01' = {
  scope: xrefStorage
  name: guid(xrefStorage.id, logicApp.id, roleStorageTableDataContributor)
  properties: {
    roleDefinitionId: subscriptionResourceId('Microsoft.Authorization/roleDefinitions', roleStorageTableDataContributor)
    principalId: logicApp.identity.principalId
    principalType: 'ServicePrincipal'
  }
}

// ------------------------------------------------------------------------------------------------
// Diagnostics -> one Log Analytics workspace (dead-letter counts, workflow runtime)
// ------------------------------------------------------------------------------------------------
resource sbDiagnostics 'Microsoft.Insights/diagnosticSettings@2021-05-01-preview' = {
  scope: serviceBus
  name: 'to-log-analytics'
  properties: {
    workspaceId: logAnalytics.id
    logs: [ { categoryGroup: 'allLogs', enabled: true } ]
    metrics: [ { category: 'AllMetrics', enabled: true } ]
  }
}

resource logicDiagnostics 'Microsoft.Insights/diagnosticSettings@2021-05-01-preview' = {
  scope: logicApp
  name: 'to-log-analytics'
  properties: {
    workspaceId: logAnalytics.id
    logs: [ { category: 'WorkflowRuntime', enabled: true } ]
    metrics: [ { category: 'AllMetrics', enabled: true } ]
  }
}

resource deadLetterAlert 'Microsoft.Insights/metricAlerts@2018-03-01' = {
  name: '${baseName}-sb-deadletter'
  location: 'global'
  properties: {
    description: 'Supplier integration: messages in a dead-letter queue need replay or a fix.'
    severity: 2
    enabled: true
    scopes: [ serviceBus.id ]
    evaluationFrequency: 'PT5M'
    windowSize: 'PT15M'
    criteria: {
      'odata.type': 'Microsoft.Azure.Monitor.SingleResourceMultipleMetricCriteria'
      allOf: [
        {
          name: 'DeadLettered'
          metricName: 'DeadletteredMessages'
          metricNamespace: 'Microsoft.ServiceBus/namespaces'
          operator: 'GreaterThan'
          threshold: 0
          timeAggregation: 'Maximum'
          criterionType: 'StaticThresholdCriterion'
        }
      ]
    }
  }
}

output logicAppName string = logicApp.name
output logicAppPrincipalId string = logicApp.identity.principalId
output serviceBusNamespace string = '${serviceBus.name}.servicebus.windows.net'
output xrefTableEndpoint string = xrefTableEndpoint
