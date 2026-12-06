package com.example.myapplication

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import com.example.myapplication.data.AppContainer

/**
 * Lightweight ViewModel that loads categories (with nested sub-categories and filter options)
 * and regions/cities from the bootstrap app-data call.
 * Used by non-home screens to power HomeHeaderHelper tabs and Edit Ad pickers/labels.
 */
class SharedCategoriesViewModel(app: Application) : AndroidViewModel(app) {

    private val _categories = MutableLiveData<List<ApiCategory>>(emptyList())
    val categories: LiveData<List<ApiCategory>> get() = _categories

    private val _regions = MutableLiveData<List<RegionItem>>(emptyList())
    val regions: LiveData<List<RegionItem>> get() = _regions

    private val _allCities = MutableLiveData<List<CityItem>>(emptyList())
    val allCities: LiveData<List<CityItem>> get() = _allCities

    init { loadCategories() }

    private fun loadCategories() {
        viewModelScope.launch {
            val data = AppContainer.catalog.appData().getOrNull() ?: return@launch
            val arr = data.optJSONArray("categories")
            if (arr != null) {
                _categories.value = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optInt("id")
                    val nameAr = o.optString("name_ar", "")
                    if (id == 0 || id == 1 || nameAr.trim() == "الرئيسية" || nameAr.trim() == "الرئيسيه") return@mapNotNull null

                    val subArr = o.optJSONArray("sub_categories") ?: JSONArray()
                    val subs = (0 until subArr.length()).mapNotNull { j ->
                        val s = subArr.optJSONObject(j) ?: return@mapNotNull null
                        val optArr = s.optJSONArray("filter_options") ?: JSONArray()
                        val opts = (0 until optArr.length()).mapNotNull { k ->
                            val fo = optArr.optJSONObject(k) ?: return@mapNotNull null
                            ApiFilterOption(
                                id = fo.optInt("id"),
                                nameAr = fo.optString("name_ar", ""),
                                nameEn = fo.optString("name_en", "").ifEmpty { null }
                            )
                        }
                        ApiSubCategory(
                            id = s.optInt("id"),
                            nameAr = s.optString("name_ar", ""),
                            nameEn = s.optString("name_en", "").ifEmpty { null },
                            iconName = if (s.isNull("icon")) null else s.optString("icon").ifEmpty { null },
                            filterOptions = opts
                        )
                    }

                    ApiCategory(
                        id = id,
                        nameAr = nameAr,
                        nameEn = o.optString("name_en", "").ifEmpty { null },
                        iconName = if (o.isNull("icon")) null else o.optString("icon").ifEmpty { null },
                        subCategories = subs
                    )
                }
            }

            val regionsArr = data.optJSONArray("regions")
            if (regionsArr != null) {
                val parsedRegions = mutableListOf<RegionItem>()
                val parsedCities = mutableListOf<CityItem>()
                for (i in 0 until regionsArr.length()) {
                    val r = regionsArr.optJSONObject(i) ?: continue
                    val regId = r.optInt("id")
                    parsedRegions.add(
                        RegionItem(
                            id = regId,
                            nameAr = r.optString("name_ar", ""),
                            nameEn = r.optString("name_en", "").ifEmpty { null }
                        )
                    )
                    val citiesArr = r.optJSONArray("cities") ?: continue
                    for (j in 0 until citiesArr.length()) {
                        val c = citiesArr.optJSONObject(j) ?: continue
                        parsedCities.add(
                            CityItem(
                                id = c.optInt("id"),
                                nameAr = c.optString("name_ar", ""),
                                nameEn = c.optString("name_en", "").ifEmpty { null },
                                regionId = regId
                            )
                        )
                    }
                }
                _regions.value = parsedRegions
                _allCities.value = parsedCities
            }
        }
    }
}
