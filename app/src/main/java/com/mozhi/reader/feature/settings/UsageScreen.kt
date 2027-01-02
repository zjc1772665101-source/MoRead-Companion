package com.mozhi.reader.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.ui.components.*
import java.math.BigDecimal
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

private fun BigDecimal.display() = stripTrailingZeros().toPlainString()
private fun Long?.display() = this?.let { "%,d".format(it) } ?: "—"

@Composable
internal fun UsageScreen(state: SettingsUiState, back: () -> Unit) {
    val context = LocalContext.current
    val ledger = remember(context) { UsageLedger.get(context) }
    var period by rememberSaveable { mutableIntStateOf(1) }
    var editing by remember { mutableStateOf<UsageModel?>(null) }
    var failed by remember { mutableStateOf(false) }
    val today = LocalDate.now()
    val since = when (period) { 0 -> today; 1 -> today.withDayOfMonth(1); else -> LocalDate.of(1970,1,1) }
    val flow = remember(since) { ledger.observe(since).catch { failed = true } }
    val report by flow.collectAsStateWithLifecycle(initialValue = null)
    val current = report
    val rows = current?.rows.orEmpty()
    val prices = current?.prices.orEmpty()
    val groups = rows.groupBy { it.model }
    val known = state.models.filter { it.type == AiModelType.CHAT }.map { UsageModel(it.providerId, it.modelName) }
    val models = (groups.keys + known).distinct()
    val names = state.providers.associate { it.id to it.name } + (com.mozhi.reader.ai.client.ACP_USAGE_PROVIDER to "ACP")
    MoReadSecondaryPage(title = stringResource(R.string.usage_open), onBack = back) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(R.string.usage_period_day, R.string.usage_period_month, R.string.usage_period_all).forEachIndexed { i, title ->
                    FilterChip(selected = period == i, onClick = { period = i }, label = { Text(stringResource(title)) })
                }
            }
        }
        item {
            val amounts = rows.mapNotNull { row ->
                val price = prices[row.model] ?: ModelPrice.reference
                price.estimate(row.count)?.let { price.currency to it }
            }.groupBy({ it.first }, { it.second }).map { (unit, parts) ->
                unit + " " + parts.fold(BigDecimal.ZERO, BigDecimal::add).display()
            }
            val total = rows.mapNotNull { it.count.total }.takeIf { it.isNotEmpty() }?.sum()
            val missing = rows.sumOf { it.count.missing }
            val heading = when {
                rows.isEmpty() -> R.string.usage_by_model
                rows.any { it.model !in prices } -> R.string.usage_current
                else -> R.string.usage_custom_total
            }
            MoReadSection(title = stringResource(heading)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when {
                        failed -> Text(stringResource(R.string.usage_error))
                        current == null -> Text(stringResource(R.string.usage_loading))
                        rows.isEmpty() -> Text(stringResource(R.string.usage_empty))
                        else -> {
                            Text(amounts.joinToString("  ·  ").ifEmpty { "—" }, style = MaterialTheme.typography.headlineSmall)
                            Text(stringResource(R.string.usage_total, total.display(), rows.sumOf { it.count.calls }))
                            if (missing > 0) Text(stringResource(R.string.usage_unpriced, missing), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (models.any { it !in prices }) Text(stringResource(R.string.usage_reference), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.usage_note), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        items(models) { model ->
            val price = prices[model] ?: ModelPrice.reference
            MoReadSection(title = names[model.provider] ?: stringResource(R.string.usage_others)) {
                if (model.provider == com.mozhi.reader.ai.client.ACP_USAGE_PROVIDER)
                    MoReadRow(title = model.name, subtitle = stringResource(R.string.acp_task_usage_unknown))
                else MoReadRow(title = model.name, onClick = { editing = model },
                    subtitle = stringResource(R.string.usage_rate, price.currency, price.input.display(), price.output.display()),
                    trailing = { Text(stringResource(if (model in prices) R.string.usage_configured else R.string.usage_reference_tag),
                        color = MaterialTheme.colorScheme.primary) })
                val subtotal = groups[model].orEmpty().mapNotNull { price.estimate(it.count) }
                if (subtotal.size > 1) Text(stringResource(R.string.usage_amount,
                    price.currency + " " + subtotal.fold(BigDecimal.ZERO, BigDecimal::add).display()),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp), style = MaterialTheme.typography.titleMedium)
                groups[model].orEmpty().forEach { row ->
                    MoReadRowDivider()
                    val c = row.count
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(stringResource(row.task.title), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.usage_total, c.total.display(), c.calls))
                        Text(stringResource(R.string.map_tokens, c.input.display(), c.output.display(), c.reasoning.display()),
                            style = MaterialTheme.typography.bodySmall)
                        if (c.cached != null) Text(stringResource(R.string.usage_cache_count, c.cached.display()), style = MaterialTheme.typography.bodySmall)
                        price.estimate(c)?.let { Text(stringResource(R.string.usage_amount, price.currency + " " + it.display())) }
                        if (c.missing > 0) Text(stringResource(R.string.usage_unpriced,c.missing), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    editing?.let { model ->
        PriceDialog(model, prices[model] ?: ModelPrice.reference, { editing = null }) { value ->
            ledger.setPrice(model, value)
            editing = null
        }
    }
}

@Composable
private fun PriceDialog(model: UsageModel, price: ModelPrice, dismiss: () -> Unit, save: suspend (ModelPrice?) -> Unit) {
    val scope = rememberCoroutineScope()
    var unit by remember { mutableStateOf(price.currency) }
    val fields = remember { mutableStateListOf(price.input.display(),price.output.display(),price.cached?.display().orEmpty()) }
    var failed by remember { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    fun commit(value: ModelPrice?) {
        writing = true
        scope.launch {
            try { save(value) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true; writing = false }
        }
    }
    val parsed = runCatching {
        fun amount(s: String): BigDecimal {
            require(s.matches(Regex("[0-9]{1,12}([.,][0-9]{1,12})?")))
            return s.replace(',', '.').toBigDecimal()
        }
        ModelPrice(unit, amount(fields[0]), amount(fields[1]), fields[2].takeIf { it.isNotBlank() }?.let(::amount))
    }.getOrNull()
    AlertDialog(onDismissRequest = dismiss, title = { Text(model.name) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.usage_price_unit))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("CNY","USD").forEach { currency ->
                    FilterChip(selected = currency == unit, onClick = { unit = currency }, label = { Text(currency) })
                }
            }
            listOf(R.string.usage_input,R.string.usage_output,R.string.usage_cache).forEachIndexed { i, title ->
                OutlinedTextField(value = fields[i], onValueChange = { fields[i] = it }, singleLine = true,
                    label = { Text(stringResource(title)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            }
            if (parsed == null || failed) Text(stringResource(if (failed) R.string.usage_error else R.string.usage_rate_hint))
            TextButton(enabled = !writing, onClick = { commit(null) }) { Text(stringResource(R.string.usage_reset)) }
        }
    }, confirmButton = { TextButton(enabled = parsed != null && !writing, onClick = { commit(parsed) }) {
        Text(stringResource(android.R.string.ok)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) } })
}
