id = "novel_updates"
name = "Novel Updates"
version = "1.0.0"
baseUrl = "https://www.novelupdates.com/"
language = "en"
icon = "https://raw.githubusercontent.com/HnDK0/external-sources/main/icons/novelupdates.png"
content_type = "database"
referer = "https://www.novelupdates.com/"

local function fetchDoc(url)
    local resp = http_get(url)
    if not resp or not resp.success then
        local code = resp and resp.code or -1
        local msg = resp and resp.body or "Network request failed"
        error("HTTP " .. tostring(code) .. ": " .. tostring(msg))
    end
    return resp:toHtml(baseUrl)
end

local function extractPageNumber(href)
    if not href or href == "" then return nil end
    local q = string.match(href, "[?&]pg=(%d+)")
    if q then return tonumber(q) end
    local seg = string.match(href, "/pg/(%d+)")
    if seg then return tonumber(seg) end
    local fallback = string.match(href, "pg=(%d+)")
    if fallback then return tonumber(fallback) end
    return nil
end

local function isLastPage(doc, page)
    local maxPage = nil
    for _, a in ipairs(doc:select("a[href*='pg='], a[href*='/pg/']")) do
        local num = extractPageNumber(a:attr("href"))
        if num and (maxPage == nil or num > maxPage) then
            maxPage = num
        end
    end
    if maxPage == nil then return true end
    return page >= maxPage
end

local function parseSearchList(doc, page)
    local items = {}
    for _, box in ipairs(doc:select(".search_main_box_nu")) do
        local titleEl = box:select_first(".search_title > a[href]")
        if titleEl then
            local imgEl = box:select_first(".search_img_nu > img[src]")
            table.insert(items, {
                title = string_trim(titleEl.text or ""),
                url = titleEl.href or "",
                cover = imgEl and imgEl.src or "",
                description = ""
            })
        end
    end
    return {
        items = items,
        hasNext = not isLastPage(doc, page)
    }
end

local function collectSectionLinks(doc, headingText)
    local out = {}
    for _, h5 in ipairs(doc:select("h5")) do
        if h5:has_class("seriesother") and string_trim(h5.text or "") == headingText then
            local sib = h5:next_sibling()
            while sib ~= nil do
                local tag = string.lower(sib.tag_name or "")
                if tag == "h5" then
                    break
                end
                if tag == "a" and sib:has_attr("href") then
                    table.insert(out, {
                        title = string_trim(sib.text or ""),
                        url = sib.href or "",
                        cover = "",
                        description = ""
                    })
                end
                sib = sib:next_sibling()
            end
            break
        end
    end
    return out
end

function getCatalog(index)
    local page = (index or 0) + 1
    local url = baseUrl .. "novelslisting?sort=2&order=2&status=1"
    if page > 1 then
        url = url .. "&pg=" .. tostring(page)
    end
    return parseSearchList(fetchDoc(url), page)
end

function getSearchFilters()
    local doc = fetchDoc(baseUrl .. "series-finder/")
    local genres = {}
    local seen = {}
    for _, el in ipairs(doc:select(".genreme")) do
        local genreName = string_trim(el.text or "")
        local gid = string_trim(el:attr("genreid") or "")
        if genreName ~= "" and gid ~= "" and not seen[genreName] then
            seen[genreName] = true
            table.insert(genres, {
                id = gid,
                name = genreName
            })
        end
    end
    return genres
end

function searchByTitle(index, input)
    local page = (index or 0) + 1
    local url = baseUrl .. "series-finder/?sf=1&sh=" .. url_encode(input or "") .. "&sort=sdate&order=desc"
    if page > 1 then
        url = url .. "&pg=" .. tostring(page)
    end
    return parseSearchList(fetchDoc(url), page)
end

function searchByFilters(index, includedIds, excludedIds)
    local page = (index or 0) + 1
    local url = baseUrl .. "series-finder/?sf=1"
    if includedIds and #includedIds > 0 then
        url = url .. "&gi=" .. table.concat(includedIds, ",") .. "&mgi=and"
    end
    if excludedIds and #excludedIds > 0 then
        url = url .. "&ge=" .. table.concat(excludedIds, ",")
    end
    url = url .. "&sort=sdate&order=desc"
    if page > 1 then
        url = url .. "&pg=" .. tostring(page)
    end
    return parseSearchList(fetchDoc(url), page)
end

function getBookData(bookUrl)
    local doc = fetchDoc(bookUrl)

    local authors = {}
    local authorsContainer = doc:select_first("#showauthors")
    if authorsContainer then
        for _, a in ipairs(authorsContainer:select("a[href]")) do
            local aName = string_trim(a.text or "")
            if aName ~= "" then
                table.insert(authors, {
                    name = aName,
                    url = a.href
                })
            end
        end
    end

    local genres = {}
    for _, a in ipairs(doc:select("#seriesgenre a")) do
        local gName = string_trim(a.text or "")
        local gid = string_trim(a:attr("gid") or "")
        if gName ~= "" then
            table.insert(genres, {
                id = gid ~= "" and gid or gName,
                name = gName
            })
        end
    end

    local tags = {}
    for _, a in ipairs(doc:select("#showtags a")) do
        local tName = string_trim(a.text or "")
        if tName ~= "" then
            table.insert(tags, tName)
        end
    end

    local alternativeTitles = {}
    local assocEl = doc:select_first("#editassociated")
    if assocEl then
        local assocText = html_text(assocEl.outer_html)
        for _, line in ipairs(string_split(assocText, "\n")) do
            local trimmed = string_trim(line)
            if trimmed ~= "" then
                table.insert(alternativeTitles, trimmed)
            end
        end
    end

    local titleEl = doc:select_first(".seriestitlenu")
    local descEl = doc:select_first("#editdescription")
    local typeEl = doc:select_first(".genre, .type")
    local imgEl = doc:select_first("div.seriesimg > img[src]")

    return {
        title = titleEl and string_trim(titleEl.text or "") or "",
        description = descEl and string_trim(html_text(descEl.outer_html)) or "",
        alternativeTitles = alternativeTitles,
        authors = authors,
        tags = tags,
        genres = genres,
        bookType = typeEl and string_trim(typeEl.text or "") or "",
        relatedBooks = collectSectionLinks(doc, "Related Series"),
        similarRecommended = collectSectionLinks(doc, "Recommendations"),
        coverImageUrl = imgEl and imgEl.src or nil
    }
end

function getAuthorData(authorUrl)
    local doc = fetchDoc(authorUrl)
    local books = {}
    for _, box in ipairs(doc:select(".search_main_box_nu")) do
        local titleEl = box:select_first(".search_title > a[href]")
        if titleEl then
            local imgEl = box:select_first(".search_img_nu > img[src]")
            table.insert(books, {
                title = string_trim(titleEl.text or ""),
                url = titleEl.href or "",
                cover = imgEl and imgEl.src or "",
                description = ""
            })
        end
    end
    local nameEl = doc:select_first("h3.mypage.followauthor")
    return {
        name = nameEl and string_trim(nameEl.text or "") or "",
        books = books
    }
end
