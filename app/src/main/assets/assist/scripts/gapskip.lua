-- Audio-match primary detector for intro/outro; jumpskip online DBs act as fallback.
-- Android lean-assist edition: uses native FFmpeg + Chromaprint via script-message (no Python).

local utils = require("mp.utils")
local msg = require("mp.msg")

local script_name = mp.get_script_name()
local found, done, active_kind, prompted, started = {}, {}, nil, {}, false
local req_seq = 0
local active_req_id = nil
local active_path = nil

local function is_auto_skip()
    local opts = mp.get_property_native("script-opts") or {}
    local v = opts["gapskip-auto_skip"]
    return v == "yes" or v == "true" or v == "1"
end

local function publish_state(state_name, ranges)
    local kinds = {}
    for kind, _ in pairs(ranges or {}) do
        kinds[kind] = true
    end
    mp.set_property_native("user-data/gapskip/kinds", kinds)
    mp.set_property("user-data/gapskip/state", state_name)
end

mp.register_script_message("assist-gap-reply", function(req_id, status, payload)
    if req_id ~= active_req_id then
        return
    end
    local path = mp.get_property("path")
    if path ~= active_path then
        return
    end
    active_req_id = nil
    if status ~= "OK" or not payload or payload == "" then
        found = {}
        publish_state("done", {})
        return
    end
    found = utils.parse_json(payload) or {}
    for kind, range in pairs(found) do
        msg.info(string.format("audio match %s %.1f - %.1f", kind, range[1], range[2]))
    end
    publish_state("done", found)
end)

local function analyse()
    local path = mp.get_property("path")
    if started then
        return
    end
    if not path or (path:match("^%a[%w+.-]*://") and not path:match("^content://")) then
        publish_state("done", {})
        return
    end
    started = true
    active_path = path
    req_seq = req_seq + 1
    active_req_id = tostring(req_seq)
    publish_state("pending", {})
    msg.info("matching audio for intro/outro (native)")
    local expanded = mp.command_native({ "expand-path", path })
    mp.commandv("script-message", "assist-gap-detect", active_req_id, script_name, expanded, "intro,outro")
end

local function clear_active()
    if active_kind then
        mp.remove_key_binding("gapskip_skip")
        active_kind = nil
    end
end

local function skip_kind(kind)
    if not kind or not found[kind] then
        return
    end
    done[kind] = true
    local target = found[kind][2]
    local duration = mp.get_property_number("duration", 0)
    if kind == "outro" and duration - target <= 8 then
        target = duration
    end
    clear_active()
    mp.commandv("seek", target, "absolute+exact")
    mp.osd_message("Skipped " .. kind .. " (audio match)", 2)
    msg.info("skipped " .. kind)
end

local function skip_active()
    skip_kind(active_kind)
end

mp.register_event("file-loaded", function()
    clear_active()
    found, done, prompted, started = {}, {}, {}, false
    active_req_id, active_path = nil, nil
    analyse()
end)

mp.register_event("end-file", function()
    clear_active()
    found = {}
    active_req_id, active_path = nil, nil
    publish_state("idle", {})
end)

mp.observe_property("time-pos", "number", function(_, now)
    if not now or mp.get_property_native("user-data/jumpskip/enabled") == false then
        clear_active()
        return
    end
    local matched = nil
    for kind, range in pairs(found) do
        if now >= range[1] and now < range[2] - 1 then
            matched = kind
            break
        end
    end
    if matched then
        if is_auto_skip() and not done[matched] then
            skip_kind(matched)
            return
        end
        if active_kind ~= matched then
            active_kind = matched
            mp.add_forced_key_binding("Tab", "gapskip_skip", skip_active)
            if not prompted[matched] then
                prompted[matched] = true
                mp.osd_message("Tap/Press Tab to skip " .. matched .. " (audio match)", 3)
            end
        end
    else
        clear_active()
    end
end)
