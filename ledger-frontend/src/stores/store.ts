import {defineStore} from "pinia";
import {getAllBookApi} from "@/apis/book";
import {EnumStorageKey} from "@/enum";
import type {Book} from "@/interface";
import * as storage from "@/utils/storage";

let bookLoadVersion = 0;

export const useStore = defineStore("main", {
    state: () => {
        return {
            selectedBillCategoryId: 0,
            bookId: Number(),
            books: [] as Book[],
            booksLoading: true,
            booksError: "",
            currentBill: Object(),
            currentBillType: String()
        };
    },
    getters: {},
    actions: {
        selectBook(id: number) {
            this.bookId = this.books.some(book => book.id === id) ? id : this.books[0]?.id ?? 0;
            if (this.bookId) storage.set(EnumStorageKey.bookId, this.bookId);
            else storage.remove(EnumStorageKey.bookId);
        },
        async loadBooks(newTitle?: string) {
            const version = ++bookLoadVersion;
            this.booksLoading = true;
            this.booksError = "";
            try {
                const {bookList} = await getAllBookApi(true);
                if (version !== bookLoadVersion || !storage.get(EnumStorageKey.token)) return;
                this.books = bookList;
                const newId = bookList.find(book => book.title === newTitle)?.id;
                this.selectBook(newId ?? (this.bookId || storage.get<number>(EnumStorageKey.bookId) || 0));
            } catch {
                if (version === bookLoadVersion && storage.get(EnumStorageKey.token)) this.booksError = "账本加载失败，请重试。";
            } finally {
                if (version === bookLoadVersion) this.booksLoading = false;
            }
        }
    }
});
