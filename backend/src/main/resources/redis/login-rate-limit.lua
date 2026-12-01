#!lua
-- Dùng mặc định của Redis 7+, không bật allow-oom: từ chối script khi Redis đã vượt giới hạn bộ nhớ.
-- KEYS[1]: key của tầng đang kiểm tra; ARGV: giới hạn, cửa sổ (ms), mã duy nhất của lượt.
local key = KEYS[1]
local limit = tonumber(ARGV[1])
local windowMillis = tonumber(ARGV[2])
local member = ARGV[3]

if not limit or limit < 1 or limit ~= math.floor(limit)
    or not windowMillis or windowMillis < 1
    or windowMillis ~= math.floor(windowMillis)
    or not member or member == '' then
    return redis.error_reply('Invalid rate limit arguments')
end

-- Lệnh TIME của Redis trả về hai giá trị:
-- 1. Unix timestamp (giây)
-- 2. Phần microgiây của giây hiện tại
local clock = redis.call('TIME')
local nowMillis = tonumber(clock[1]) * 1000
    + math.floor(tonumber(clock[2]) / 1000)
local cutoff = nowMillis - windowMillis -- mốc thời gian mà các request cũ hơn hoặc bằng mốc đó sẽ không còn được tính.

-- ZREMRANGEBYSCORE key min max |-> xóa tất cả member có score nằm trong [min, max]
redis.call('ZREMRANGEBYSCORE', key, '-inf', cutoff) -- -inf: Âm vô cùng | cutoff: Mốc hết hạn của request
local count = redis.call('ZCARD', key) -- ZCARD trả về số lượng member hiện tại trong Sorted Set.

if count >= limit then
    -- Khi giảm limit mà giữ lịch sử cũ, cần đợi đủ member ra khỏi window.
    local blockingIndex = count - limit
    local blocking = redis.call('ZRANGE', key, blockingIndex, blockingIndex, 'WITHSCORES')
    local retryAfterMillis = math.max(1, tonumber(blocking[2]) + windowMillis - nowMillis)
    -- Lượt bị chặn không được thêm vào lịch sử và không kéo dài TTL của key.
    return {0, retryAfterMillis}
end

-- Ghi lượt trước khi xác thực; mật khẩu đúng hay sai đều giữ lượt đã được tính.
redis.call('ZADD', key, nowMillis, member) -- Score là timestamp, member là mã duy nhất của lượt.
-- Hết một cửa sổ kể từ lượt được nhận cuối cùng thì toàn bộ lịch sử này không còn hiệu lực.
redis.call('PEXPIRE', key, windowMillis) -- Thiết lập thời gian sống của key tính bằng mili giây.
return {1, 0}
