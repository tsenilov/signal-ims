package win.tshm.signalims.ui

import win.tshm.signalims.R
import win.tshm.signalims.localized
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.ui.semantics.heading
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import win.tshm.signalims.control.Option

internal val Option.explanation: String get() = when (this) {
    Option.LTE -> localized(R.string.help_make_calls_over_4g_without_dropping, "Телефон сможет звонить по сети 4G. Это полезно, если при звонке пропадает быстрый интернет или телефон уходит в 2G.\n\nПри применении signal-ims откроет VoLTE в профиле и включит звонки по 4G для этой SIM. Оператор должен разрешить услугу на вашем номере.")
    Option.WIFI -> localized(R.string.help_make_and_receive_calls_over_wi, "Позволяет принимать и совершать обычные звонки через Wi-Fi там, где плохо ловит мобильная сеть. Номер остаётся прежним.\n\nПри применении включатся звонки по Wi-Fi. Проверьте условия и завершите настройку услуги у оператора. В роуминге действует отдельная настройка.")
    Option.NR -> localized(R.string.help_call_over_a_standalone_5g_network, "Позволяет звонить через автономную сеть 5G (SA). Без поддержки VoNR у оператора телефон может использовать VoLTE. Если у вас только 4G, оставьте этот пункт выключенным.")
    Option.NR_BOTH -> localized(R.string.nr_both_detail, hint + ". " + nrLimit)
    Option.NR_NSA -> localized(R.string.nr_nsa_detail, hint + ". " + nrLimit)
    Option.NR_SA -> localized(R.string.nr_sa_detail, hint + ". " + nrLimit)
    Option.NR_PLUS -> localized(R.string.nr_icon_detail, "Android сможет показывать 5G+ для некоторых подключений 5G. Выбор значка не влияет на покрытие или скорость.")
    Option.NR_SIGNAL -> localized(R.string.nr_bars_detail, "Android будет иначе переводить мощность сигнала в деления. Полосок может стать больше или меньше, хотя качество связи не изменится.")
    Option.VT -> localized(R.string.network_vt_help, "Разрешает видеозвонки оператора (VT) в приложении «Телефон». Услуга нужна обоим абонентам. Возможна дополнительная плата.")
    Option.ROAM -> localized(R.string.help_allow_wi_fi_calling_by_default, "Позволяет Android по умолчанию использовать звонки через Wi-Fi в роуминге. Понадобится работающий VoWiFi.\n\nОператор может тарифицировать такие звонки отдельно. Проверьте тариф перед поездкой.")
    Option.UT -> localized(R.string.help_manage_call_waiting_and_forwarding_via, "Позволяет телефону управлять услугами оператора через IMS, например ожиданием вызова или переадресацией. Само переключение не перенаправляет ваши звонки.")
    Option.CROSS -> localized(R.string.help_if_this_sim_loses_coverage_calls, "Если эта SIM потеряет покрытие, звонок может пройти через мобильный интернет второй SIM. Нужна поддержка телефона и сети.\n\nРасходуется трафик второй SIM. В роуминге возможна доплата.")
    Option.IMS -> localized(R.string.help_show_registration_if_supported_by_android, "Добавляет системный индикатор регистрации, если прошивка его поддерживает. Не влияет на подключение к сети. Состояние в signal-ims проверяется независимо.")
    Option.APN -> localized(R.string.help_allow_manual_setup_of_mobile_data, "Открывает возможность вручную добавить точку доступа для мобильного интернета. Новые APN не создаются. Обычно для звонков этот пункт не нужен.")
    Option.RADIO -> localized(R.string.help_keep_the_mobile_network_type_visible, "Оставляет обозначение типа мобильной сети в строке состояния при подключении к Wi-Fi. Влияет только на отображение.")
    Option.FOUR_G -> localized(R.string.help_show_4g_instead_of_lte_speed, "Заменяет значок LTE на 4G. Скорость и покрытие останутся прежними. При выборе отключится вариант «4G LTE».")
    Option.FOUR_LTE -> localized(R.string.help_use_the_full_4g_lte_label, "Показывает полную надпись «4G LTE» вместо LTE. При выборе отключится вариант «4G вместо LTE». Доступность зависит от прошивки.")
    Option.WIFI_ICON -> localized(R.string.help_ask_android_to_show_a_wi, "Просит Android показать значок звонков по Wi-Fi в строке состояния. Если значок не появился, проверьте регистрацию IMS и настройки оператора.")
    Option.WIFI_NAME, Option.WIFI_SHORT, Option.WIFI_CALLING -> title + "\n\n" + win.tshm.signalims.control.wifiLabelHelp
    Option.LTE_PLUS, Option.HIDE_LTE_PLUS -> title + "\n\n" + win.tshm.signalims.control.plusHelp
}

internal val IMS_HELP get() = localized(R.string.help_ims_connects_calls_over_4g_and, "IMS — служба, через которую оператор подключает звонки по 4G и Wi-Fi. Регистрация означает, что телефон подключился к этой службе. Она не показывает, через какую сеть идёт конкретный звонок.\n\nЕсли регистрации нет, проверьте доступность услуг на номере. После применения подождите и обновите статус.")
internal val PERSIST_HELP get() = localized(R.string.help_the_app_remembers_verified_settings_for, "signal-ims запомнит подтверждённые настройки этой SIM. После перезагрузки приложение попробует вернуть их через сопряжённую беспроводную отладку. Для этого нужны Wi-Fi и доступ к отладке.\n\nВыключите для временной проверки. Отдельно включённые настройки звонков могут сохраниться. Чтобы отменить изменения, выберите «Вернуть настройки оператора».")
internal val AUTO_HELP get() = localized(R.string.help_if_android_kept_the_profile_no, "Если Android сам сохранил профиль, повторная запись не нужна. Для возврата сброшенных настроек нужны действующая пара и беспроводная отладка.\n\nПосле проверки задача завершается. Постоянно держать приложение открытым не нужно.")
internal val ACCESS_HELP get() = localized(R.string.help_a_code_is_needed_only_for, "Код нужен при первом сопряжении и после удаления пары. При повторном подключении Android узнаёт сохранённый ключ. Сопряжение не гарантирует право изменить профиль SIM. Используйте доверенную сеть Wi-Fi. Чтобы отозвать доступ, откройте «Для разработчиков» → «Беспроводная отладка» и удалите пару signal-ims.")

@Composable
internal fun GroupHeading(title: String?, leading: @Composable () -> Unit = {}, help: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            leading()
            if (title != null) Text(title, Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        help()
    }
}

@Composable
internal fun GroupHelp(title: String, options: List<Option>, readOnly: Boolean = false) {
    Explanation(title) {
        if (Option.LTE in options) {
            if (readOnly) {
                Text(localized(R.string.offline_read_only, "Для изменений нужен Wi-Fi"),
                    color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
            }
            Text(localized(R.string.profile_help, "Переключатели задают профиль SIM. Подписи показывают, где сейчас доступны звонки. Время в карточке — последняя проверка IMS."))
            Spacer(Modifier.height(18.dp))
        }
        options.filterNot { it in displayAlternatives }.forEachIndexed { index, option ->
            if (index > 0) Spacer(Modifier.height(18.dp))
            Text(option.title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            Text(option.explanation, Modifier.padding(top = 4.dp))
        }
    }
}

internal val nrAutoHelp get() = localized(R.string.nr_auto, "Оставьте выбор оператору, если связь работает.")
internal val NrPolicy.summary get() = localized(R.string.nr_live_profile, "В профиле SIM · $label", label)

@Composable
internal fun NrGuide(title: String, policy: NrPolicy) = Explanation(title) {
    val t = MaterialTheme.typography
    val accent = MaterialTheme.colorScheme.primary
    Text(policy.summary, style = t.titleMedium, color = accent)
    Text(localized(R.string.nr_basics, "Разрешённые режимы не подтверждают подключение к 5G."), Modifier.padding(top = 8.dp))
    Text(localized(R.string.nr_choose, "Что выбрать"), Modifier.padding(top = 16.dp), style = t.titleMedium, color = accent)
    Text(nrAutoHelp, Modifier.padding(top = 4.dp))
    for (mode in nrModes + listOf(Option.NR_PLUS, Option.NR_SIGNAL)) {
        Text(mode.title, Modifier.padding(top = 16.dp), style = t.titleMedium, color = accent)
        Text(mode.explanation, Modifier.padding(top = 4.dp))
    }
    Text(nrLimit, Modifier.padding(top = 16.dp), style = t.bodyMedium)
}

@Composable
internal fun HelpButton(title: String, help: String) = Explanation(title) { Text(help) }

@Composable
private fun Explanation(title: String, content: @Composable ColumnScope.() -> Unit) {
    var show by remember(title) { mutableStateOf(false) }
    IconButton(onClick = { show = true }, modifier = Modifier.testTag("info-$title")) {
        Icon(Icons.Outlined.Info, localized(R.string.help_about_1, "Пояснение · $title", title), Modifier.size(20.dp),
            tint = LocalContentColor.current.copy(alpha = 0.72f))
    }
    if (show) HelpDialog(title, { show = false }, content)
}

@Composable
internal fun HelpDialog(title: String, dismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), content = content) },
        confirmButton = { TextButton(onClick = dismiss) { Text(localized(R.string.help_got_it, "Понятно")) } },
    )
}
