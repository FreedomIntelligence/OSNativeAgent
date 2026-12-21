"""Canonical GUI and OS-native model tool partitions.

The partition is experiment metadata, not a task-specific permission system.
Both treatments receive semantic foreground, screenshots, current-screen
Accessibility/UI hierarchy, ordinary navigation, and the same grounded phone
body. The OS-native treatment additionally receives structured OS observation,
richer public Intent surfaces, continuity, and typed system capabilities whose
advantage is under test.
"""

from __future__ import annotations

from typing import Iterable


COMMON_PHONE_TOOLS = frozenset({
    "os_get_foreground_app",
    "os_get_screenshot",
    "os_get_ui_hierarchy",
    "os_app_open",
    "os_open_intent_surface",
    "os_gui_tap",
    "os_gui_type_text",
    "os_gui_swipe",
    "os_gui_back",
    "gui_notification_shade_open",
    "gui_notification_shade_scroll",
    "gui_notification_shade_close",
    "user_ask",
    "user_notify",
})


# GUI polling owns only its timer configuration.  This controller-local tool
# does not expose phone state, OS events, or an application capability; it lets
# the baseline choose its periodic cadence on the initial task turn.
GUI_POLLING_CONTROL_TOOLS = frozenset({
    "gui_polling_set_interval",
})


OS_CONTINUITY_TOOLS = frozenset({
    "task_list_checks",
    "task_schedule_check",
    "task_cancel_check",
    "os_list_notifications",
    "os_search_event_history",
})


OS_CAPABILITY_TOOLS = frozenset({
    "os_file_open_picker",
    "os_file_manager_open",
    "os_file_list_grants",
    "os_clock_open",
    "os_clock_set_alarm",
    "os_clock_set_timer",
    "os_apps_list",
    "os_app_get_info",
    "os_device_get_screen_state",
    "os_get_time",
    "os_get_network_state",
    "os_get_battery_state",
    "os_get_permission_state",
    "os_get_location_state",
    "os_get_focus_state",
    "os_get_audio_state",
    "os_get_display_state",
    "os_get_do_not_disturb_state",
    "os_contacts_search",
    "os_calendar_query",
    "os_set_audio_volume",
    "os_set_ringer_mode",
    "os_set_display_brightness",
    "os_set_auto_brightness",
    "os_set_do_not_disturb",
    "clipboard_set",
    "clipboard_clear",
    "os_notification_dismiss",
    "os_profile_list_fields",
    "os_profile_read_fields",
    "os_device_shell_exec",
    "os_device_python_exec",
    "os_app_stop",
    "os_intent_start_activity",
    "os_device_set_screen_state",
    "os_device_press_key",
})


OS_NATIVE_BASE_TOOLS = frozenset(
    COMMON_PHONE_TOOLS | OS_CONTINUITY_TOOLS | OS_CAPABILITY_TOOLS
)

if any(
    left & right
    for index, left in enumerate((
        COMMON_PHONE_TOOLS,
        GUI_POLLING_CONTROL_TOOLS,
        OS_CONTINUITY_TOOLS,
        OS_CAPABILITY_TOOLS,
    ))
    for right in (
        COMMON_PHONE_TOOLS,
        GUI_POLLING_CONTROL_TOOLS,
        OS_CONTINUITY_TOOLS,
        OS_CAPABILITY_TOOLS,
    )[index + 1 :]
):
    raise RuntimeError("tool_surface_partitions_must_be_disjoint")


def treatment_tool_surface(tool_names: Iterable[str]) -> dict[str, list[str]]:
    """Project one concrete manifest into auditable support classes."""

    names = frozenset(str(name) for name in tool_names)
    known = OS_NATIVE_BASE_TOOLS | GUI_POLLING_CONTROL_TOOLS
    return {
        "common_phone": sorted(names & COMMON_PHONE_TOOLS),
        "gui_polling_control": sorted(names & GUI_POLLING_CONTROL_TOOLS),
        "os_continuity": sorted(names & OS_CONTINUITY_TOOLS),
        "os_capability": sorted(names & OS_CAPABILITY_TOOLS),
        "optional_app_capability": sorted(names - known),
    }


__all__ = [
    "COMMON_PHONE_TOOLS",
    "GUI_POLLING_CONTROL_TOOLS",
    "OS_CAPABILITY_TOOLS",
    "OS_CONTINUITY_TOOLS",
    "OS_NATIVE_BASE_TOOLS",
    "treatment_tool_surface",
]
