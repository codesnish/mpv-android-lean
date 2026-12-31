-- Download English subtitles only when a provider has a file-hash match or embedded reference confirms sync.
-- Android lean-assist edition: uses native FFmpeg + HTTPS bridge via script-message (no Python).

local msg = require("mp.msg")

local script_name = mp.get_script_name()
local language = "en"
local bitmap = { hdmv_pgs_subtitle = true, dvd_subtitle = true, dvb_subtitle = true, xsub = true }

local pending = {}
local inflight = {}
local req_seq = 0

local function english(track)
    local lang = (track.lang or ""):lower()
    return lang == "en" or lang == "eng" or lang:find("^en%-") ~= nil
end

local function signs_or_forced(track)
    if track.forced then
        return true
    end
    local title = (track.title or ""):lower()
    if title == "" then
        return false
    end
    if title:find("dialog", 1, true) or title:find("full", 1, true) then
        return false
    end
    return title:find("sign", 1, true) ~= nil
        or title:find("song", 1, true) ~= nil
        or title:find("forced", 1, true) ~= nil
        or title:find("lyric", 1, true) ~= nil
end

local function preferred_sub_loaded()
    local best
    for _, track in ipairs(mp.get_property_native("track-list") or {}) do
        local unlabelled = track.external and (track.lang or "") == ""
        if track.type == "sub" and not bitmap[track.codec] and not signs_or_forced(track)
            and (english(track) or unlabelled) then
            if not best or (english(track) and not english(best))
                or (english(track) == english(best) and track.external and not best.external) then
                best = track
            end
        end
    end
    if best then
        mp.set_property_native("sid", best.id)
        mp.set_property_bool("sub-visibility", true)
        return best
    end
    local current = mp.get_property_native("current-tracks/sub")
    if current and bitmap[current.codec] then
        mp.set_property("sid", "no")
    end
    return nil
end

local function local_file()
    local path = mp.get_property("path")
    if not path or path == "" then
        return nil
    end
    if path:match("^%a[%w+.-]*://") then
        return nil
    end
    return path
end

mp.register_script_message("assist-sub-reply", function(req_id, status, payload)
    local ctx = inflight[req_id]
    if not ctx then
        return
    end
    inflight[req_id] = nil
    pending[ctx.path] = nil

    if local_file() ~= ctx.path then
        return
    end

    if ctx.mode == "verify" then
        if status == "VALID" then
            msg.info("autosub-synced: existing subtitle verified in sync")
            if ctx.manual then
                mp.osd_message("Subtitles are in sync", 3)
            end
            return
        end
        if status == "REPLACED" and payload and payload ~= "" then
            mp.commandv("sub-remove", ctx.track_id)
            mp.commandv("sub-add", payload, "select")
            mp.set_property_bool("sub-visibility", true)
            mp.osd_message("Replaced unsynced subtitles", 3)
            msg.info("autosub-synced replaced unsynced subtitle with " .. payload)
            return
        end
        if status == "UNSYNCED" then
            msg.warn("autosub-synced: existing subtitle is out of sync and no synced replacement was found")
            mp.osd_message("Subtitles out of sync (no synced match found)", 4)
            return
        end
        msg.error("autosub-synced verify error: " .. tostring(payload))
        if ctx.manual then
            mp.osd_message("Subtitle sync check failed", 3)
        end
        return
    end

    -- download mode
    if status == "OK" and payload and payload ~= "" then
        mp.commandv("sub-add", payload, "select")
        mp.set_property_bool("sub-visibility", true)
        mp.osd_message("Loaded frame-synced subtitles", 3)
        msg.info("autosub-synced saved " .. payload)
        return
    end
    if status == "NONE" then
        mp.osd_message("No frame-synced subtitles for this file", 3)
        msg.info("autosub-synced: no synced match")
        return
    end
    msg.error("autosub-synced error: " .. tostring(payload))
    mp.osd_message("Subtitle download failed", 3)
end)

local function verify_external(path, track, manual)
    local sub_path = track["external-filename"]
    if not sub_path or sub_path == "" or pending[path] then
        return
    end
    pending[path] = true
    if manual then
        mp.osd_message("Checking subtitle sync...", 120)
    end
    req_seq = req_seq + 1
    local req_id = tostring(req_seq)
    inflight[req_id] = { mode = "verify", path = path, track_id = track.id, manual = manual }
    mp.commandv("script-message", "assist-sub-verify", req_id, script_name, path, language, sub_path)
end

local function download(manual)
    local path = local_file()
    if not path then
        return
    end
    local existing = preferred_sub_loaded()
    if existing then
        if existing.external then
            verify_external(path, existing, manual)
        else
            msg.info("autosub-synced: embedded text subtitle already present, skipping download")
            if manual then
                mp.osd_message("Embedded text subtitles already active", 3)
            end
        end
        return
    end
    if pending[path] then
        return
    end
    pending[path] = true
    mp.osd_message("Looking for frame-synced subtitles...", 120)
    req_seq = req_seq + 1
    local req_id = tostring(req_seq)
    inflight[req_id] = { mode = "download", path = path, manual = manual }
    mp.commandv("script-message", "assist-sub-download", req_id, script_name, path, language)
end

mp.register_event("file-loaded", function() download(false) end)
mp.add_key_binding("b", "download", function() download(true) end)
