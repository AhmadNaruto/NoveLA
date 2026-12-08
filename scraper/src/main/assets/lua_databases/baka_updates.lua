id = "baka_updates"
name = "Baka-Updates"
version = "1.0.0"
baseUrl = "https://www.mangaupdates.com/"
language = "en"
icon = "https://raw.githubusercontent.com/HnDK0/external-sources/main/icons/manga-updates.png"
content_type = "database"
referer = "https://www.mangaupdates.com/"

local function fetchDoc(url)
    local resp = http_get(url)
    if not resp or not resp.success then
        local code = resp and resp.code or -1
        local msg = resp and resp.body or "Network request failed"
        error("HTTP " .. tostring(code) .. ": " .. tostring(msg))
    end
    return resp:toHtml(baseUrl)
end

local function removeNovelTag(s)
    if not s or s == "" then return "" end
    s = string_trim(s)
    if string_ends_with(s, "(Novel)") then
        s = string.sub(s, 1, #s - #"(Novel)")
    end
    return string_trim(s)
end

local function urlDecode(str)
    if not str or str == "" then return "" end
    str = string.gsub(str, "+", " ")
    str = string.gsub(str, "%%(%x%x)", function(hex)
        return string.char(tonumber(hex, 16))
    end)
    return str
end

local function getQueryParam(url, key)
    if not url then return nil end
    local query = string.match(url, "%?(.+)$")
    if not query then return nil end
    query = string.match(query, "^([^#]+)") or query
    for _, pair in ipairs(string_split(query, "&")) do
        local k, v = string.match(pair, "^([^=]+)=(.*)$")
        if k == key then
            return urlDecode(v)
        end
    end
    return nil
end

local function findEntry(doc, header)
    local fallback = nil
    for _, b in ipairs(doc:select("div.sCat > b")) do
        local txt = string_trim(b.own_text or b.text or "")
        local normalized = string_trim(string.gsub(txt, ":$", ""))
        if normalized == header then
            local parent = b:parent()
            if parent then
                return parent:next_sibling()
            end
        elseif fallback == nil and string.find(txt, header, 1, true) then
            local parent = b:parent()
            if parent then
                fallback = parent:next_sibling()
            end
        end
    end
    return fallback
end

local function parseSearchList(doc)
    local items = {}
    for _, card in ipairs(doc:select(".col-12.col-lg-6.p-3.text")) do
        local link = card:select_first("div.text > a[href]")
        if link then
            local img = card:select_first("img[src]")
            local descEl = card:select_first("div.text.flex-grow-1")
            table.insert(items, {
                title = removeNovelTag(link.text or ""),
                url = link.href or "",
                cover = img and img.src or "",
                description = descEl and removeNovelTag(descEl.text or "") or ""
            })
        end
    end

    local hasNext = false
    for _, a in ipairs(doc:select("a[href]")) do
        if string.find(a.text or "", "Next Page", 1, true) then
            hasNext = true
            break
        end
    end

    return {
        items = items,
        hasNext = hasNext
    }
end

local function splitLines(raw)
    local out = {}
    if not raw or raw == "" then return out end
    for _, line in ipairs(string_split(raw, "\n")) do
        local trimmed = string_trim(line)
        if trimmed ~= "" then
            table.insert(out, trimmed)
        end
    end
    return out
end

function getCatalog(index)
    local page = (index or 0) + 1
    local url = baseUrl .. "series.html?type=novel&perpage=50&orderby=rating"
    if page > 1 then
        url = url .. "&page=" .. tostring(page)
    end
    return parseSearchList(fetchDoc(url))
end

function getSearchFilters()
    local doc = fetchDoc(baseUrl .. "series.html?act=genresearch")
    local genres = {}
    local seen = {}
    for _, el in ipairs(doc:select(".p-1.col-6.text")) do
        local name = string_trim(el.text or "")
        if name ~= "" and not seen[name] then
            seen[name] = true
            table.insert(genres, {
                id = name,
                name = name
            })
        end
    end
    return genres
end

function searchByTitle(index, input)
    local page = (index or 0) + 1
    local url = baseUrl .. "series.html?perpage=50&type=novel&search=" .. url_encode(input or "")
    if page > 1 then
        url = url .. "&page=" .. tostring(page)
    end
    return parseSearchList(fetchDoc(url))
end

function searchByFilters(index, includedIds, excludedIds)
    local page = (index or 0) + 1
    local url = baseUrl .. "series.html?type=novel&perpage=50"
    if page > 1 then
        url = url .. "&page=" .. tostring(page)
    end
    if includedIds and #includedIds > 0 then
        url = url .. "&genre=" .. url_encode(table.concat(includedIds, "_"))
    end
    if excludedIds and #excludedIds > 0 then
        url = url .. "&exclude_genre=" .. url_encode(table.concat(excludedIds, "_"))
    end
    return parseSearchList(fetchDoc(url))
end

function getBookData(bookUrl)
    local doc = fetchDoc(bookUrl)

    local relatedBooks = {}
    local catRecEl = findEntry(doc, "Category Recommendations")
    if catRecEl then
        for _, a in ipairs(catRecEl:select("a[href]")) do
            table.insert(relatedBooks, {
                title = removeNovelTag(a.text or ""),
                url = a.href or "",
                cover = "",
                description = ""
            })
        end
    end

    local similarRecommended = {}
    local recEl = findEntry(doc, "Recommendations")
    if recEl then
        for _, a in ipairs(recEl:select("a[href]")) do
            table.insert(similarRecommended, {
                title = removeNovelTag(a.text or ""),
                url = a.href or "",
                cover = "",
                description = ""
            })
        end
    end

    local authors = {}
    local authorsEl = findEntry(doc, "Author(s)")
    if authorsEl then
        for _, a in ipairs(authorsEl:select("a[href]")) do
            local href = a.href or ""
            if string_starts_with(href, "https://www.mangaupdates.com/author/") then
                table.insert(authors, {
                    name = string_trim(a.text or ""),
                    url = href
                })
            elseif string_starts_with(href, "https://www.mangaupdates.com/submit.html?act=add_author") then
                local authorParam = getQueryParam(href, "author")
                if authorParam and string_trim(authorParam) ~= "" then
                    table.insert(authors, {
                        name = string_trim(authorParam),
                        url = nil
                    })
                end
            end
        end
    end

    local description = ""
    local descEl = findEntry(doc, "Description")
    if descEl then
        local target = descEl:select_first("[id=div_desc_more]") or descEl:select_first("div")
        if target then
            for _, a in ipairs(target:select("a")) do
                a:remove()
            end
            description = string_trim(html_text(target.outer_html))
        end
    end

    local tags = {}
    local catEl = findEntry(doc, "Categories")
    if catEl then
        for _, a in ipairs(catEl:select("li > a")) do
            local tName = string_trim(a.text or "")
            if tName ~= "" then
                table.insert(tags, tName)
            end
        end
    end

    local imgContainer = findEntry(doc, "Image")
    local imgEl = imgContainer and imgContainer:select_first("img[src]")
    local coverImageUrl = imgEl and imgEl.src or ""

    local genres = {}
    local genreEl = findEntry(doc, "Genre")
    if genreEl then
        local links = genreEl:select("a")
        local limit = #links - 1
        for i = 1, limit do
            local gName = string_trim(links[i].text or "")
            if gName ~= "" then
                table.insert(genres, {
                    id = gName,
                    name = gName
                })
            end
        end
    end

    local assocEl = findEntry(doc, "Associated Names")
    local alternativeTitles = assocEl and splitLines(html_text(assocEl.outer_html)) or {}

    local titleEl = doc:select_first(".releasestitle.tabletitle")
    local typeEl = findEntry(doc, "Type")

    return {
        title = titleEl and removeNovelTag(titleEl.text or "") or "",
        description = description,
        alternativeTitles = alternativeTitles,
        authors = authors,
        tags = tags,
        genres = genres,
        bookType = typeEl and string_trim(typeEl.text or "") or "",
        relatedBooks = relatedBooks,
        similarRecommended = similarRecommended,
        coverImageUrl = coverImageUrl
    }
end

function getAuthorData(authorUrl)
    local doc = fetchDoc(authorUrl)

    local imgContainer = findEntry(doc, "Image")
    local imgEl = imgContainer and imgContainer:select_first("img[src]")
    local coverImageUrl = imgEl and imgEl.src or ""

    local commentsEl = findEntry(doc, "Comments")
    local description = commentsEl and string_trim(commentsEl.text or "") or ""

    local genres = {}
    local genreEl = findEntry(doc, "Genres")
    if genreEl then
        local links = genreEl:select("a")
        local limit = #links - 1
        for i = 1, limit do
            local gName = string_trim(links[i].text or "")
            if gName ~= "" then
                table.insert(genres, gName)
            end
        end
    end

    local books = {}
    for _, a in ipairs(doc:select(".pl-2.col-md-5.col-7.text-truncate.text > a[href]")) do
        local rawTitle = string_trim(a.text or "")
        if string_ends_with(rawTitle, "(Novel)") then
            table.insert(books, {
                title = removeNovelTag(rawTitle),
                url = a.href or "",
                cover = "",
                description = ""
            })
        end
    end

    local nameEl = doc:select_first(".releasestitle.tabletitle")
    local assocEl = findEntry(doc, "Associated Names")
    local associatedNames = assocEl and splitLines(html_text(assocEl.outer_html)) or {}

    return {
        name = nameEl and removeNovelTag(nameEl.text or "") or "",
        coverImageUrl = coverImageUrl,
        description = description,
        associatedNames = associatedNames,
        genres = genres,
        books = books
    }
end
